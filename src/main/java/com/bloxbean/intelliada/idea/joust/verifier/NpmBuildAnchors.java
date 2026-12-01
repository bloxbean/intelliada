package com.bloxbean.intelliada.idea.joust.verifier;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.NpmBuild;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * An npm project's anchors and signing gate (ADR-005 D12/D13 "npm (M3b)", L51).
 * <ul>
 *   <li>Contracts come from the {@code build/joust/contracts.json} bytes IntelliAda read once and fingerprinted: each
 *   entry's {@code description} and {@code script}; the hash is recomputed from the script, never taken from a field.</li>
 *   <li>The shared verifiers come from the matching <b>npm reviewed set</b>: their script hashes were recorded from that
 *   engine at review time and are equal to the reviewed Gradle {@code julc-state-verifier} jar's ({@code checkedAgainst}).
 *   IntelliAda never runs the engine (I9).</li>
 *   <li>The gate: the 14 package files the host fingerprints equal one set's byte for byte (no file more or less); both
 *   packages' versions equal the label; every contract's {@code built} tuple and {@code initialize}'s
 *   {@code versions.build} and {@code versions.engine} equal the set's; every description declares a reviewed
 *   {@code x-joust.version}. Anything else does not pass the gate: read-only on mainnet; on devnets and testnets a
 *   warning, with every transaction reviewed (L52), and the shared verifiers then taken from the host's first
 *   {@code deployment} answer.</li>
 * </ul>
 */
public final class NpmBuildAnchors implements BuildAnchors {

    /** One npm reviewed set (reviewed-sets.json {@code npmSets}). */
    public record NpmSet(String label, Map<String, String> built, Map<String, String> engine, Map<String, String> files,
                         Map<String, String> verifiers, String checkedAgainst, Set<Integer> xJoustVersions) {
    }

    private static final Pattern NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{0,100}(?:\\.[A-Za-z_$][A-Za-z0-9_$]{0,100}){0,30}");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern HASH28 = Pattern.compile("[0-9a-f]{56}");

    /** One contract of the build. */
    private record Entry(JsonNode description, String hash, JsonNode built) {
    }

    private final NpmBuild build;
    private final List<NpmSet> sets;
    private volatile Map<String, Entry> entries;
    private volatile String unreadable;
    /** Unreviewed JOUST on a test network (M3B-FAB-48): each verifier's hash as the host's deployment first named it. */
    private volatile Map<String, String> provisional;

    public NpmBuildAnchors(NpmBuild build, List<NpmSet> sets) {
        this.build = build;
        this.sets = List.copyOf(sets);
    }

    public NpmBuildAnchors(NpmBuild build) {
        this(build, reviewed());
    }

    /** The npm reviewed sets built into this plugin. */
    public static List<NpmSet> reviewed() {
        try (InputStream in = NpmBuildAnchors.class.getResourceAsStream("/joust/reviewed-sets.json")) {
            if (in == null) return List.of();
            return parse(HostJson.parse(in.readNBytes(256 * 1024)));
        } catch (IOException | HostJson.Malformed | RuntimeException e) {
            // Every npm project is then read-only; say why once (M3B-FAB-50).
            com.intellij.openapi.diagnostic.Logger.getInstance(NpmBuildAnchors.class).warn("JOUST: the npm reviewed sets cannot be read", e);
            return List.of();
        }
    }

    static List<NpmSet> parse(JsonNode n) {
        List<NpmSet> out = new ArrayList<>();
        for (JsonNode s : n.path("npmSets")) {
            String label = s.path("label").textValue();
            Map<String, String> files = new TreeMap<>();
            s.path("files").fields().forEachRemaining(e -> files.put(e.getKey(), e.getValue().textValue()));
            Map<String, String> verifiers = strings(s.path("verifiers"));
            Set<Integer> xv = new java.util.HashSet<>();
            for (JsonNode v : s.path("xJoustVersions")) {
                if (!v.isIntegralNumber() || !v.canConvertToInt()) throw new IllegalStateException("a malformed reviewed version");
                xv.add(v.intValue());
            }
            if (label == null || label.isBlank() || xv.isEmpty() || files.size() != NpmBuild.HOST_FILES.size() + NpmBuild.RUNTIME_FILES.size()
                    || files.values().stream().anyMatch(h -> h == null || !HEX64.matcher(h).matches())
                    || !HASH28.matcher(String.valueOf(verifiers.get("OutputVerifier"))).matches()
                    || !HASH28.matcher(String.valueOf(verifiers.get("MapVerifier"))).matches()) {
                throw new IllegalStateException("a malformed npm reviewed set");
            }
            out.add(new NpmSet(label, strings(s.path("built")), strings(s.path("engine")), Map.copyOf(files), verifiers,
                    s.path("checkedAgainst").asText(""), Set.copyOf(xv)));
        }
        return List.copyOf(out);
    }

    private static Map<String, String> strings(JsonNode o) {
        Map<String, String> m = new LinkedHashMap<>();
        o.fields().forEachRemaining(e -> {
            if (!e.getValue().isTextual()) throw new IllegalStateException("a malformed npm reviewed set");
            m.put(e.getKey(), e.getValue().textValue());
        });
        return Map.copyOf(m);
    }

    /**
     * M3B-FAB-48: an npm JOUST no set matches, on a devnet or testnet. The shared verifiers are then taken from the host's
     * {@code deployment} answers (their {@code scriptHashes}), which the session marks unreviewed and reviews. Each
     * verifier is taken the first time an answer names it (M3B-FAB-51: a non-map contract's answer names no map
     * verifier); a later answer naming another hash for it fails the deployment check. Never used for network id 1.
     */
    public synchronized void provisionalVerifiers(JsonNode deployment) {
        if (matchingSet() != null) return;
        Map<String, String> m = new LinkedHashMap<>(provisional == null ? Map.of() : provisional);
        for (String k : List.of("outputVerifier", "mapVerifier")) {
            JsonNode h = deployment.path("scriptHashes").path(k);
            if (h.isTextual() && HASH28.matcher(h.textValue()).matches()) m.putIfAbsent(k.equals("outputVerifier") ? "OutputVerifier" : "MapVerifier", h.textValue());
        }
        if (!m.isEmpty()) provisional = Map.copyOf(m);
    }

    /** The set whose 14 package files the build's are, byte for byte, or null. */
    public @Nullable NpmSet matchingSet() {
        Map<String, String> have = new TreeMap<>();
        for (NpmBuild.File f : build.files()) if (f.pkg() != null) have.put(f.pkg() + "/" + f.rel(), f.sha256());
        for (NpmSet s : sets) if (s.files().equals(have)) return s;
        return null;
    }

    /** The first package file that differs from the closest set (fewest differing files; M3B-FAB-50), for the message. */
    private String firstDifference() {
        if (sets.isEmpty()) return "this IntelliAda has no npm reviewed set";
        String best = null;
        int fewest = Integer.MAX_VALUE;
        for (NpmSet s : sets) {
            String first = null;
            int n = 0;
            for (NpmBuild.File f : build.files()) {
                if (f.pkg() == null) continue;
                if (!f.sha256().equals(s.files().get(f.pkg() + "/" + f.rel()))) {
                    n++;
                    if (first == null) first = f.pkg() + "/" + f.rel() + " differs from JOUST " + s.label() + "'s";
                }
            }
            if (first != null && n < fewest) {
                fewest = n;
                best = first;
            }
        }
        return best != null ? best : "the installed files are not one reviewed set's";
    }

    private Map<String, Entry> entries() throws JoustAnchors.Refused {
        Map<String, Entry> e = entries;
        if (e != null) return e;
        if (unreadable != null) throw new JoustAnchors.Refused(unreadable);
        try {
            e = read(build.contracts());
        } catch (JoustAnchors.Refused r) {
            unreadable = r.getMessage();
            throw r;
        }
        entries = e;
        return e;
    }

    static Map<String, Entry> read(byte[] contractsJson) throws JoustAnchors.Refused {
        JsonNode root;
        try {
            root = HostJson.parseResource(contractsJson);
        } catch (HostJson.Malformed m) {
            throw new JoustAnchors.Refused("the build's " + NpmBuild.CONTRACTS + " is not valid JSON");
        }
        if (!root.isArray()) throw new JoustAnchors.Refused("the build's " + NpmBuild.CONTRACTS + " is not a list of contracts");
        Map<String, Entry> out = new LinkedHashMap<>();
        for (JsonNode c : root) {
            JsonNode d = c.path("description");
            JsonNode description;
            try {
                description = d.isTextual() ? HostJson.parseResource(d.textValue().getBytes(java.nio.charset.StandardCharsets.UTF_8)) : d;
            } catch (HostJson.Malformed m) {
                throw new JoustAnchors.Refused("a description in " + NpmBuild.CONTRACTS + " is not valid JSON");
            }
            JsonNode x = description.path("x-joust");
            String pkg = x.path("package").textValue(), name = x.path("contract").textValue();
            if (pkg == null || name == null || !NAME.matcher(pkg + "." + name).matches()) {
                throw new JoustAnchors.Refused("a description in " + NpmBuild.CONTRACTS + " does not name its package and contract");
            }
            String contract = pkg + "." + name;
            String script = c.path("script").textValue();
            if (script == null || !script.matches("(?:[0-9a-fA-F]{2})+")) throw new JoustAnchors.Refused(contract + " has no script in the build");
            String hash = JoustAnchors.scriptHash(HexFormat.of().parseHex(script));
            if (out.put(contract, new Entry(description, hash, c.path("built"))) != null) {
                throw new JoustAnchors.Refused("the build lists " + contract + " twice");
            }
        }
        return out;
    }

    @Override
    public List<String> describedContracts() throws JoustAnchors.Refused {
        return List.copyOf(entries().keySet());
    }

    @Override
    public JsonNode description(String contract) throws JoustAnchors.Refused {
        return contractScript(contract).description();
    }

    @Override
    public JoustAnchors.ContractScript contractScript(String contract) throws JoustAnchors.Refused {
        Entry e = entries().get(contract);
        if (e == null) throw new JoustAnchors.Refused("no description of " + contract + " in the build");
        return new JoustAnchors.ContractScript(e.description(), e.hash(), -1);
    }

    @Override
    public JoustAnchors.Anchors derive(String contract, int networkId) throws JoustAnchors.Refused {
        if (networkId != 0 && networkId != 1) throw new JoustAnchors.Refused("network id " + networkId + " is neither 0 nor 1");
        Network network = networkId == 1 ? Networks.mainnet() : Networks.testnet();
        JoustAnchors.ContractScript cs = contractScript(contract);
        NpmSet set = matchingSet();
        Map<String, String> verifiers;
        if (set != null) {
            verifiers = set.verifiers();
        } else if (networkId == 0 && !sets.isEmpty()) {
            // M3B-FAB-48: unreviewed, on a test network only: the host's own verifiers once it named them, else the newest
            // reviewed set's (a verifier the host later names otherwise fails the deployment check).
            Map<String, String> v = new LinkedHashMap<>(sets.get(sets.size() - 1).verifiers());
            Map<String, String> p = provisional;
            if (p != null) v.putAll(p);
            verifiers = Map.copyOf(v);
        } else {
            throw new JoustAnchors.Refused("the shared verifiers cannot be anchored: " + firstDifference());
        }
        byte[] h = HexFormat.of().parseHex(cs.hash());
        String address = cs.description().path("x-joust").path("stakeSelf").asBoolean(false)
                ? AddressProvider.getBaseAddress(Credential.fromScript(h), Credential.fromScript(h), network).toBech32()
                : AddressProvider.getEntAddress(Credential.fromScript(h), network).toBech32();
        String reward = AddressProvider.getRewardAddress(Credential.fromScript(h), network).toBech32();
        JoustAnchors.Script map = cs.description().path("definitions").has("org.julclang.state.api.MerkleMap")
                ? verifier(verifiers.get("MapVerifier"), network) : null;
        return new JoustAnchors.Anchors(cs.description(), networkId, new JoustAnchors.Script("PlutusScriptV3", cs.hash(), address, reward),
                verifier(verifiers.get("OutputVerifier"), network), map, -1, -1, -1);
    }

    private static JoustAnchors.Script verifier(String hash, Network network) {
        byte[] h = HexFormat.of().parseHex(hash);
        return new JoustAnchors.Script("PlutusScriptV3", hash, AddressProvider.getEntAddress(Credential.fromScript(h), network).toBech32(),
                AddressProvider.getRewardAddress(Credential.fromScript(h), network).toBech32());
    }

    @Override
    public JoustSigningGate.Gate gate(JsonNode initialize, int networkId) {
        Map<String, Entry> es;
        try {
            es = entries();
        } catch (JoustAnchors.Refused r) {
            return new JoustSigningGate.Gate(false, "read-only: " + r.getMessage(), Map.of());
        }
        if (es.isEmpty()) return new JoustSigningGate.Gate(false, "read-only: the build describes no contract", Map.of());
        Map<String, JoustAnchors.Anchors> anchors = new LinkedHashMap<>();
        for (String c : es.keySet()) {
            try {
                anchors.put(c, derive(c, networkId));
            } catch (JoustAnchors.Refused r) {
                return new JoustSigningGate.Gate(false, "read-only: " + c + " cannot be anchored: " + r.getMessage(), Map.copyOf(anchors));
            }
        }
        NpmSet set = matchingSet();
        if (set == null) return new JoustSigningGate.Gate(false, "read-only: " + firstDifference(), Map.copyOf(anchors));
        String why = versionsDiffer(set, es, initialize);
        if (why != null) return new JoustSigningGate.Gate(false, "read-only: " + why, Map.copyOf(anchors));
        return new JoustSigningGate.Gate(true, "JOUST " + set.label() + " (reviewed, npm)", Map.copyOf(anchors));
    }

    private @Nullable String versionsDiffer(NpmSet set, Map<String, Entry> es, JsonNode initialize) {
        if (!set.label().equals(build.hostVersion()) || !set.label().equals(build.runtimeVersion())) {
            return "the installed @julclang/joust is " + build.hostVersion() + " and @julclang/joust-runtime " + build.runtimeVersion()
                    + ", not the reviewed " + set.label();
        }
        JsonNode versions = initialize.path("versions");
        if (!matches(versions.path("build"), set.built()) || !matches(versions.path("engine"), set.engine())) {
            return "the host reports versions " + versions + ", not JOUST " + set.label() + "'s";
        }
        for (var e : es.entrySet()) {
            if (!matches(e.getValue().built(), set.built())) {
                return e.getKey() + " was built by " + e.getValue().built() + ", not JOUST " + set.label() + " (run joust build)";
            }
            JsonNode v = e.getValue().description().path("x-joust").path("version");
            if (!v.isIntegralNumber() || !v.canConvertToInt() || !set.xJoustVersions().contains(v.intValue())) {
                return "a description declares x-joust.version " + v + ", which " + set.label() + " was not reviewed with";
            }
        }
        return null;
    }

    /** Every key of {@code want} is present in {@code have} with exactly that text. */
    private static boolean matches(JsonNode have, Map<String, String> want) {
        if (want.isEmpty()) return false;
        for (var w : want.entrySet()) {
            JsonNode v = have.get(w.getKey());
            if (v == null || !v.isTextual() || !v.textValue().equals(w.getValue())) return false;
        }
        return true;
    }
}
