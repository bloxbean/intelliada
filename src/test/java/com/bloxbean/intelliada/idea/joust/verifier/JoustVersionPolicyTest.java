package com.bloxbean.intelliada.idea.joust.verifier;

import com.bloxbean.intelliada.idea.joust.JoustTestTools;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** ADR-005 D12 (L31), I29: the panel signs only with a reviewed JOUST, else it stays read-only. */
public class JoustVersionPolicyTest {

    private static final String LABEL = "0.1.0-pre3-01bad1f-SNAPSHOT";

    /** The local kit's five runtime jars (tool-gated: the reviewed JOUST in ~/.m2). */
    private static List<Path> kitJars(String test) {
        List<Path> out = new ArrayList<>();
        for (String a : JoustVersionPolicy.ARTIFACTS) {
            Path p = Path.of(System.getProperty("user.home"), ".m2/repository/org/julclang", a, LABEL, a + "-" + LABEL + ".jar");
            if (!Files.isRegularFile(p)) {
                if (JoustTestTools.required()) throw new AssertionError(test + " needs the reviewed JOUST kit in ~/.m2");
                System.out.println("JOUST-SKIPPED " + test);
                return null;
            }
            out.add(p);
        }
        return out;
    }

    private static JsonNode init(String engine) {
        ObjectNode n = HostJson.object();
        n.putObject("versions").putObject("engine").put("joust", engine);
        return n;
    }

    private static JsonNode desc(int version) {
        ObjectNode d = HostJson.object();
        d.putObject("x-joust").put("version", version);
        return d;
    }

    @Test
    public void theBuiltInSetIsWellFormed() {
        var sets = JoustVersionPolicy.reviewed();
        assertEquals("the kit and its Maven Central release (M3B-FAB-47)", 2, sets.size());
        assertEquals(LABEL, sets.get(0).label());
        assertEquals(Set.of(2), sets.get(0).xJoustVersions());
        assertEquals(RELEASE, sets.get(1).label());
        for (String a : List.of("julc-state-api", "julc-state-serve", "julc-state-verifier")) {
            assertEquals(a + " is the kit's", sets.get(0).jars().get(a), sets.get(1).jars().get(a));
        }
    }

    private static final String RELEASE = "0.1.0-pre3";

    /**
     * M3B-FAB-47 (tool-gated: {@code JOUST_RELEASED_KIT}, a directory with the five Maven Central 0.1.0-pre3 jars): the
     * release signs, and it is the reviewed kit's code: every entry of each jar equals the kit's, except classes whose
     * only difference is the version string compiled into their constant pools.
     */
    @Test
    public void theReleasedKitSignsAndIsTheKitsCode() throws Exception {
        String dir = System.getenv("JOUST_RELEASED_KIT");
        List<Path> kit = kitJars("theReleasedKitSignsAndIsTheKitsCode");
        if (dir == null || kit == null) {
            if (JoustTestTools.required() && dir == null) throw new AssertionError("JOUST_RELEASED_KIT is not set");
            System.out.println("JOUST-SKIPPED theReleasedKitSignsAndIsTheKitsCode");
            return;
        }
        List<Path> released = new ArrayList<>();
        for (int i = 0; i < JoustVersionPolicy.ARTIFACTS.size(); i++) {
            String a = JoustVersionPolicy.ARTIFACTS.get(i);
            Path r = Path.of(dir, a + "-" + RELEASE + ".jar");
            assertTrue(r.toString(), Files.isRegularFile(r));
            released.add(r);
            try (var kz = new java.util.zip.ZipFile(kit.get(i).toFile()); var rz = new java.util.zip.ZipFile(r.toFile())) {
                java.util.Set<String> names = new java.util.TreeSet<>();
                kz.stream().forEach(e -> names.add(e.getName()));
                java.util.Set<String> rnames = new java.util.TreeSet<>();
                rz.stream().forEach(e -> rnames.add(e.getName()));
                assertEquals(a + ": the same entries", names, rnames);
                for (String n : names) {
                    byte[] k = kz.getInputStream(kz.getEntry(n)).readAllBytes(), x = rz.getInputStream(rz.getEntry(n)).readAllBytes();
                    if (java.util.Arrays.equals(k, x)) continue;
                    assertTrue(a + "!" + n + " differs beyond its version string", n.endsWith(".class"));
                    assertArrayEquals(a + "!" + n + " differs beyond its version string",
                            ClassVersionText.normalized(k, LABEL, RELEASE), ClassVersionText.normalized(x, LABEL, RELEASE));
                }
            }
        }
        var rel = SnapshotOf.create(released, Files.createTempDirectory("policy-release"));
        var v = JoustVersionPolicy.check(JoustVersionPolicy.reviewed(), rel.spec(), rel.snapshot(), init(RELEASE), 25, List.of(desc(2)));
        assertTrue(v.why(), v.maySign());
        assertEquals(RELEASE, v.label());
    }

    @Test
    public void theReviewedJarsMaySignAndEveryDeviationIsReadOnly() throws Exception {
        List<Path> jars = kitJars("theReviewedJarsMaySignAndEveryDeviationIsReadOnly");
        if (jars == null) return;
        var sets = JoustVersionPolicy.reviewed();
        var ok = SnapshotOf.create(jars, Files.createTempDirectory("policy"));
        assertTrue(JoustVersionPolicy.check(sets, ok.spec(), ok.snapshot(), init(LABEL), 25, List.of(desc(2))).maySign());
        // I29: a bumped x-joust.version.
        assertFalse(JoustVersionPolicy.check(sets, ok.spec(), ok.snapshot(), init(LABEL), 25, List.of(desc(3))).maySign());
        // M33A-CDX-6: a version that narrows to a reviewed one (4294967298 is 2 as an int) is not that version.
        ObjectNode wide = HostJson.object();
        wide.putObject("x-joust").put("version", 4294967298L);
        assertFalse(JoustVersionPolicy.check(sets, ok.spec(), ok.snapshot(), init(LABEL), 25, List.of(wide)).maySign());
        // I29: the host reporting another engine version than the runtime jar's RuntimeVersion.
        assertFalse(JoustVersionPolicy.check(sets, ok.spec(), ok.snapshot(), init("0.1.0-other"), 25, List.of(desc(2))).maySign());
        // I29: a runtime jar whose hash is not reviewed.
        var other = new JoustVersionPolicy.ReviewedSet(LABEL, Map.of("julc-state-api", "00".repeat(32), "julc-state-runtime",
                "00".repeat(32), "julc-state-serve", "00".repeat(32), "julc-state-host", "00".repeat(32), "julc-state-verifier",
                "00".repeat(32)), Set.of(2));
        assertFalse(JoustVersionPolicy.check(List.of(other), ok.spec(), ok.snapshot(), init(LABEL), 25, List.of(desc(2))).maySign());
        ok.snapshot().delete();
        // I29: an earlier launch entry holding a same-version copy of the runtime's classes (a dir runtime, a shaded jar).
        Path shadow = Files.createTempDirectory("shadow");
        Files.createDirectories(shadow.resolve("org/julclang/state/runtime"));
        Files.writeString(shadow.resolve("org/julclang/state/runtime/RuntimeVersion.class"), "x");
        List<Path> shadowed = new ArrayList<>();
        shadowed.add(shadow);
        shadowed.addAll(jars);
        var sh = SnapshotOf.create(shadowed, Files.createTempDirectory("policy"));
        var v = JoustVersionPolicy.check(sets, sh.spec(), sh.snapshot(), init(LABEL), 25, List.of(desc(2)));
        assertFalse(v.maySign());
        assertTrue(v.why(), v.why().contains("another class-path entry"));
        sh.snapshot().delete();
        // M33A-CDX-70: a directory's exploded versioned copy is never loaded, so it supplies no runtime class.
        Path exploded = Files.createTempDirectory("exploded");
        Files.createDirectories(exploded.resolve("META-INF/versions/21/org/julclang/state/runtime"));
        Files.writeString(exploded.resolve("META-INF/versions/21/org/julclang/state/runtime/package-info.class"), "x");
        List<Path> withExploded = new ArrayList<>();
        withExploded.add(exploded);
        withExploded.addAll(jars);
        var ex = SnapshotOf.create(withExploded, Files.createTempDirectory("policy"));
        var ve = JoustVersionPolicy.check(sets, ex.spec(), ex.snapshot(), init(LABEL), 25, List.of(desc(2)));
        assertTrue(ve.why(), ve.maySign());
        ex.snapshot().delete();
    }
}
