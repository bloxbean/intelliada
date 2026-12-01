package com.bloxbean.intelliada.idea.joust.verifier;

import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.HostSpec;
import com.bloxbean.intelliada.idea.joust.host.NpmBuild;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;


/**
 * ADR-005 M3b (D11, D12, D13 npm; L51): the npm fingerprint is the host's ({@code launch.js snapshot()}), every file
 * inside the project; an npm project signs only when its 14 package files are one npm reviewed set's and the build and
 * engine versions are the set's; the verifiers come from the set.
 */
public class NpmBuildAnchorsTest extends BasePlatformTestCase {

    private static final String LABEL = "0.1.0-test";
    private static final String OV = "dd15fe5da434a91d00aa7f3a6891b77a59cfd4e442506d47189b703d";
    private static final String MV = "2d77a587c19b1851374690a5418cefba30b57856f3e935acc93275c7";

    /** A minimal installed npm project: both packages (every fingerprinted file), and a built Counter. */
    private static Path project() throws Exception {
        Path root = Files.createTempDirectory("joust-npm").toRealPath();
        Path pkg = root.resolve("node_modules/@julclang/joust"), rt = root.resolve("node_modules/@julclang/joust-runtime");
        for (String f : NpmBuild.HOST_FILES) write(pkg.resolve(f), f.equals("package.json") ? "{\"version\":\"" + LABEL + "\"}" : "// host " + f);
        for (String f : NpmBuild.RUNTIME_FILES) write(rt.resolve(f), f.equals("package.json") ? "{\"version\":\"" + LABEL + "\"}" : "// runtime " + f);
        write(root.resolve(NpmBuild.CONTRACTS), contracts("app", "Counter", "4401020304").toString());
        write(root.resolve("package.json"), "{}");
        return root;
    }

    private static ArrayNode contracts(String pkg, String name, String script) {
        ObjectNode x = HostJson.object();
        x.putObject("x-joust").put("version", 2).put("package", pkg).put("contract", name).put("validator", name + "Validator");
        ObjectNode c = HostJson.object().put("description", x.toString()).put("script", script);
        c.putObject("built").put("joust", LABEL).put("engine", LABEL).put("julc", "j");
        ArrayNode a = HostJson.MAPPER.createArrayNode();
        a.add(c);
        return a;
    }

    private static void write(Path p, String s) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, s);
    }

    private static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static NpmBuildAnchors.NpmSet set(NpmBuild b) {
        Map<String, String> files = new TreeMap<>();
        for (NpmBuild.File f : b.files()) if (f.pkg() != null) files.put(f.pkg() + "/" + f.rel(), f.sha256());
        return new NpmBuildAnchors.NpmSet(LABEL, Map.of("joust", LABEL, "engine", LABEL, "julc", "j"),
                Map.of("joust", LABEL, "image", "dev", "julc", "j"), files, Map.of("OutputVerifier", OV, "MapVerifier", MV), "g", java.util.Set.of(2));
    }

    private static ObjectNode init(String engine) {
        ObjectNode i = HostJson.object();
        ObjectNode v = i.putObject("versions");
        v.putObject("build").put("joust", LABEL).put("engine", LABEL).put("julc", "j");
        v.putObject("engine").put("joust", engine).put("image", "dev").put("julc", "j").putNull("ccl");
        return i;
    }

    public void testTheFingerprintIsTheHostsOverEveryFileByItsRealPath() throws Exception {
        Path root = project();
        NpmBuild b = NpmBuild.read(root);
        assertEquals(1 + NpmBuild.HOST_FILES.size() + NpmBuild.RUNTIME_FILES.size(), b.files().size());
        // launch.js: "<sha256> 0 dir <root-relative real path>\n", sorted by the path's UTF-8 bytes, then SHA-256.
        List<String> lines = new ArrayList<>();
        try (var walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!Files.isRegularFile(p) || rel.equals("package.json")) continue;   // the project's own is not hashed
                lines.add(rel);
            }
        }
        lines.sort((a, c) -> java.util.Arrays.compare(a.getBytes(StandardCharsets.UTF_8), c.getBytes(StandardCharsets.UTF_8)));
        StringBuilder sb = new StringBuilder();
        for (String rel : lines) sb.append(sha(Files.readAllBytes(root.resolve(rel)))).append(" 0 dir ").append(rel).append('\n');
        assertEquals(sha(sb.toString().getBytes(StandardCharsets.UTF_8)), b.digest());
        assertEquals(LABEL, b.hostVersion());
        assertEquals(LABEL, b.runtimeVersion());
    }

    public void testARuntimeOutsideTheProjectIsRefused() throws Exception {
        Path root = project();
        Path outside = Files.createTempDirectory("joust-npm-outside").toRealPath();
        Path rt = root.resolve("node_modules/@julclang/joust-runtime");
        Files.move(rt, outside.resolve("joust-runtime"));
        Files.createSymbolicLink(rt, outside.resolve("joust-runtime"));
        try {
            NpmBuild.read(root);
            fail("a runtime outside the project was accepted");
        } catch (HostSpec.Invalid e) {
            assertTrue(e.getMessage(), e.getMessage().contains("outside the project"));
        }
    }

    public void testAnUnbuiltProjectIsRefused() throws Exception {
        Path root = project();
        Files.delete(root.resolve(NpmBuild.CONTRACTS));
        try {
            NpmBuild.read(root);
            fail();
        } catch (HostSpec.Invalid e) {
            assertTrue(e.getMessage(), e.getMessage().contains("joust build"));
        }
    }

    public void testAReviewedBuildSignsWithTheSetsVerifiers() throws Exception {
        NpmBuild b = NpmBuild.read(project());
        NpmBuildAnchors a = new NpmBuildAnchors(b, List.of(set(b)));
        var gate = a.gate(init(LABEL), 0);
        assertTrue(gate.why(), gate.maySign());
        var anchors = gate.anchors().get("app.Counter");
        assertEquals(OV, anchors.outputVerifier().hash());
        assertNull("no map field, no map verifier", anchors.mapVerifier());
        assertEquals("the hash is recomputed from the script", JoustAnchors.scriptHash(HexFormat.of().parseHex("4401020304")),
                anchors.contract().hash());
    }

    public void testAnyOtherFileOrVersionIsReadOnly() throws Exception {
        Path root = project();
        NpmBuild b = NpmBuild.read(root);
        NpmBuildAnchors.NpmSet reviewed = set(b);
        // The host reports another engine.
        var g = new NpmBuildAnchors(b, List.of(reviewed)).gate(init("0.1.0-other"), 0);
        assertFalse(g.maySign());
        assertTrue(g.why(), g.why().startsWith("read-only: "));
        // One engine byte differs: no set matches, and the verifiers cannot be anchored.
        Files.writeString(root.resolve("node_modules/@julclang/joust-runtime/engine/joust-runtime.js.wasm"), "patched");
        NpmBuild changed = NpmBuild.read(root);
        g = new NpmBuildAnchors(changed, List.of(reviewed)).gate(init(LABEL), 0);
        assertFalse(g.maySign());
        assertTrue(g.why(), g.why().contains("engine/joust-runtime.js.wasm"));
        try {
            new NpmBuildAnchors(changed, List.of(reviewed)).derive("app.Counter", 1);
            fail("verifiers anchored on an unreviewed engine for mainnet");
        } catch (JoustAnchors.Refused expected) {
            // read-only
        }
        // M3B-FAB-48: on a test network the host's verifiers are taken (the session marks it unreviewed and reviews it).
        NpmBuildAnchors unreviewed = new NpmBuildAnchors(changed, List.of(reviewed));
        assertEquals("before the host names them, the newest set's", OV, unreviewed.derive("app.Counter", 0).outputVerifier().hash());
        ObjectNode dep = HostJson.object();
        String other = "ab".repeat(28);
        dep.putObject("scriptHashes").put("outputVerifier", other);
        unreviewed.provisionalVerifiers(dep);
        assertEquals(other, unreviewed.derive("app.Counter", 0).outputVerifier().hash());
        dep.putObject("scriptHashes").put("outputVerifier", OV);
        unreviewed.provisionalVerifiers(dep);
        assertEquals("only the first answer is taken", other, unreviewed.derive("app.Counter", 0).outputVerifier().hash());
        // M3B-FAB-51: a verifier an earlier answer did not name is still taken from a later one.
        String map = "cd".repeat(28);
        dep.putObject("scriptHashes").put("outputVerifier", OV).put("mapVerifier", map);
        unreviewed.provisionalVerifiers(dep);
        assertEquals(other, unreviewed.derive("app.Counter", 0).outputVerifier().hash());
        Path withMap = project();
        ObjectNode desc = HostJson.object();
        desc.putObject("x-joust").put("version", 2).put("package", "app").put("contract", "Token").put("validator", "TokenValidator");
        desc.putObject("definitions").putObject("org.julclang.state.api.MerkleMap");
        ArrayNode cs = contracts("app", "Counter", "4401020304");
        ObjectNode token = ((ObjectNode) cs.get(0).deepCopy()).put("description", desc.toString()).put("script", "4405060708");
        cs.add(token);
        Files.writeString(withMap.resolve(NpmBuild.CONTRACTS), cs.toString());
        Files.writeString(withMap.resolve("node_modules/@julclang/joust-runtime/engine/joust-runtime.js.wasm"), "patched");
        NpmBuildAnchors two = new NpmBuildAnchors(NpmBuild.read(withMap), List.of(reviewed));
        ObjectNode first = HostJson.object();
        first.putObject("scriptHashes").put("outputVerifier", OV);
        two.provisionalVerifiers(first);   // the counter's answer: no map verifier
        ObjectNode second = HostJson.object();
        second.putObject("scriptHashes").put("outputVerifier", OV).put("mapVerifier", map);
        two.provisionalVerifiers(second);   // the token's
        assertEquals("the map verifier the host named", map, two.derive("app.Token", 0).mapVerifier().hash());
        NpmBuildAnchors matched = new NpmBuildAnchors(b, List.of(reviewed));
        dep.putObject("scriptHashes").put("outputVerifier", other);
        matched.provisionalVerifiers(dep);
        assertEquals("a reviewed build never takes the host's", OV, matched.derive("app.Counter", 0).outputVerifier().hash());
    }

    public void testAContractBuiltByAnotherJoustIsReadOnly() throws Exception {
        Path root = project();
        ArrayNode c = contracts("app", "Counter", "4401020304");
        ((ObjectNode) c.get(0).get("built")).put("joust", "0.1.0-older");
        Files.writeString(root.resolve(NpmBuild.CONTRACTS), c.toString());
        NpmBuild b = NpmBuild.read(root);
        var g = new NpmBuildAnchors(b, List.of(set(b))).gate(init(LABEL), 0);
        assertFalse(g.maySign());
        assertTrue(g.why(), g.why().contains("run joust build"));
    }

    public void testAContractListedTwiceIsRefused() throws Exception {
        Path root = project();
        ArrayNode c = contracts("app", "Counter", "4401020304");
        c.add(c.get(0).deepCopy());
        Files.writeString(root.resolve(NpmBuild.CONTRACTS), c.toString());
        NpmBuild b = NpmBuild.read(root);
        assertFalse(new NpmBuildAnchors(b, List.of(set(b))).gate(init(LABEL), 0).maySign());
    }

    public void testTheShippedNpmSetWasCheckedAgainstAShippedGradleSet() {
        var npm = NpmBuildAnchors.reviewed();
        assertFalse("an npm reviewed set ships", npm.isEmpty());
        var gradle = JoustVersionPolicy.reviewed().stream().map(JoustVersionPolicy.ReviewedSet::label).toList();
        for (var s : npm) {
            assertTrue(s.checkedAgainst(), gradle.contains(s.checkedAgainst()));
            assertEquals(NpmBuild.HOST_FILES.size() + NpmBuild.RUNTIME_FILES.size(), s.files().size());
            for (String f : NpmBuild.HOST_FILES) assertTrue(f, s.files().containsKey(NpmBuild.HOST_PACKAGE + "/" + f));
            for (String f : NpmBuild.RUNTIME_FILES) assertTrue(f, s.files().containsKey(NpmBuild.RUNTIME_PACKAGE + "/" + f));
            assertEquals(s.label(), s.built().get("joust"));
            assertEquals(s.label(), s.engine().get("joust"));
            // M3B-FAB-47: the same release on Gradle (Maven Central) signs too.
            assertTrue("a Gradle set for the release " + s.label(), gradle.contains(s.label()));
        }
    }
}
