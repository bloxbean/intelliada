package com.bloxbean.intelliada.idea.joust.host;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * An npm project's dev-host launch (ADR-005 D11 "npm (M3b)"; JOUST ADR-0022 D3, D4): the project's own
 * {@code node_modules/@julclang/joust/bin/joust-host.js}, the {@code @julclang/joust-runtime} it imports, and the
 * fingerprint the host recomputes at {@code initialize} ({@code launch.js}'s {@code snapshot()} in JOUST v0.1.0-pre3):
 * {@code build/joust/contracts.json}, the runtime's engine files and the host's JavaScript closure, each by its real path
 * relative to the project root, lines {@code <sha256> 0 dir <path>\n} sorted by the path's UTF-8 bytes.
 * <p>
 * Every file is read once, here; the build ({@code contracts.json}) is kept in memory and is what IntelliAda anchors on
 * (D13), the same bytes the digest covers. Every real path must lie inside the project root. IntelliAda never runs any of
 * these files itself (I9): only the host does, after this check.
 */
public final class NpmBuild {

    public static final String HOST_PACKAGE = "@julclang/joust";
    public static final String RUNTIME_PACKAGE = "@julclang/joust-runtime";
    /** The host's closure in its own package, as {@code joust-host.js} reads it before any of it runs. */
    public static final List<String> HOST_FILES = List.of("bin/joust-host.js", "package.json", "src/host/frames.js", "src/host/guard.js",
            "src/host/launch.js", "src/host/resolve.js", "src/host/transport.js", "src/host/worker.js");
    /** The runtime's part of the closure, then its engine (read at {@code initialize}). */
    public static final List<String> RUNTIME_FILES = List.of("package.json", "src/service.js", "src/host-service.js", "src/exnref.js",
            "engine/joust-runtime.js", "engine/joust-runtime.js.wasm");
    public static final String CONTRACTS = "build/joust/contracts.json";

    static final int MAX_FILE = 64 * 1024 * 1024;
    static final int MAX_CONTRACTS = 16 * 1024 * 1024;

    /**
     * One fingerprinted file: its package ({@code null} for the build's {@code contracts.json}), its path inside that
     * package, its fingerprint path (real, relative to the root) and its SHA-256.
     */
    public record File(String pkg, String rel, String path, String sha256) {
    }

    private final Path root;
    private final Path entry;
    private final List<File> files;
    private final String digest;
    private final byte[] contracts;
    private final String hostVersion;
    private final String runtimeVersion;

    private NpmBuild(Path root, Path entry, List<File> files, String digest, byte[] contracts, String hostVersion, String runtimeVersion) {
        this.root = root;
        this.entry = entry;
        this.files = files;
        this.digest = digest;
        this.contracts = contracts;
        this.hostVersion = hostVersion;
        this.runtimeVersion = runtimeVersion;
    }

    /** The project root's real path: {@code build.snapshot} and the host's working directory. */
    public Path root() {
        return root;
    }

    /** The host entry's real path. */
    public Path entry() {
        return entry;
    }

    public List<File> files() {
        return files;
    }

    /** The fingerprint IntelliAda computed: {@code build.digest}, and what {@code initialize} must echo. */
    public String digest() {
        return digest;
    }

    /** {@code build/joust/contracts.json}, as hashed. */
    public byte[] contracts() {
        return contracts.clone();
    }

    /** {@code @julclang/joust}'s {@code package.json} version, as hashed; null when it names none. */
    public String hostVersion() {
        return hostVersion;
    }

    /** {@code @julclang/joust-runtime}'s {@code package.json} version, as hashed; null when it names none. */
    public String runtimeVersion() {
        return runtimeVersion;
    }

    /** True when the directory looks like an npm JOUST project (its host entry is installed). */
    public static boolean installed(Path moduleDir) {
        return Files.isRegularFile(moduleDir.resolve("node_modules").resolve(HOST_PACKAGE).resolve("bin").resolve("joust-host.js"));
    }

    /** Reads and fingerprints the project at {@code moduleDir}. Off the EDT. */
    public static NpmBuild read(Path moduleDir) throws HostSpec.Invalid, IOException, InterruptedException {
        Path root = moduleDir.toRealPath();
        if (!Files.isDirectory(root)) throw new HostSpec.Invalid("the project directory is missing");
        Path linked = root.resolve("node_modules").resolve(HOST_PACKAGE);
        if (!Files.isDirectory(linked)) {
            throw new HostSpec.Invalid("the project's " + HOST_PACKAGE + " is not installed (npm install)");
        }
        Path pkg = inside(root, linked, HOST_PACKAGE);
        Path runtime = inside(root, resolveRuntime(pkg), RUNTIME_PACKAGE);
        Path built = root.resolve(CONTRACTS);
        if (!Files.exists(built, LinkOption.NOFOLLOW_LINKS) && !Files.exists(built)) {
            throw new HostSpec.Invalid("the project is not built (" + CONTRACTS + " is missing): run joust build");
        }
        List<File> files = new ArrayList<>();
        List<String[]> lines = new ArrayList<>();
        byte[] contracts = null;
        String hostVersion = null, runtimeVersion = null;
        MessageDigest sha = sha256();
        record Item(String pkg, Path dir, String rel) {
        }
        List<Item> items = new ArrayList<>();
        items.add(new Item(null, root, CONTRACTS));
        for (String f : HOST_FILES) items.add(new Item(HOST_PACKAGE, pkg, f));
        for (String f : RUNTIME_FILES) items.add(new Item(RUNTIME_PACKAGE, runtime, f));
        for (Item it : items) {
            Path real = inside(root, it.dir().resolve(it.rel()), it.pkg() == null ? it.rel() : it.pkg() + "/" + it.rel());
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile()) throw new HostSpec.Invalid("not a regular file: " + root.relativize(real));
            int cap = it.pkg() == null ? MAX_CONTRACTS : MAX_FILE;
            byte[] b = HostIo.readCapped(real, cap, 60_000);
            if (b.length > cap) throw new HostSpec.Invalid("too large: " + root.relativize(real));
            String path = root.relativize(real).toString().replace(java.io.File.separatorChar, '/');
            String hash = HexFormat.of().formatHex(sha.digest(b));
            files.add(new File(it.pkg(), it.rel(), path, hash));
            lines.add(new String[]{path, hash});
            if (it.pkg() == null) contracts = b;
            else if (it.rel().equals("package.json")) {
                String v = version(b);
                if (HOST_PACKAGE.equals(it.pkg())) hostVersion = v;
                else runtimeVersion = v;
            }
        }
        lines.sort(Comparator.comparing((String[] l) -> l[0], HostSnapshot::compareUtf8));
        StringBuilder sb = new StringBuilder();
        for (String[] l : lines) sb.append(l[1]).append(" 0 dir ").append(l[0]).append('\n');
        String digest = HexFormat.of().formatHex(sha.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return new NpmBuild(root, pkg.resolve("bin").resolve("joust-host.js").toRealPath(), List.copyOf(files), digest, contracts,
                hostVersion, runtimeVersion);
    }

    /**
     * {@code @julclang/joust-runtime} as Node resolves it from the host package's real directory: the nearest
     * {@code node_modules/@julclang/joust-runtime} walking up, never inside a directory named {@code node_modules}.
     */
    static Path resolveRuntime(Path pkg) throws HostSpec.Invalid {
        for (Path dir = pkg; dir != null; dir = dir.getParent()) {
            if (dir.getFileName() != null && dir.getFileName().toString().equals("node_modules")) continue;
            Path c = dir.resolve("node_modules").resolve(RUNTIME_PACKAGE);
            if (Files.isDirectory(c)) return c;
        }
        throw new HostSpec.Invalid("the project's " + RUNTIME_PACKAGE + " is not installed (npm install)");
    }

    /** The real path of {@code p}, which must lie inside {@code root} (ADR-004 D3b; ADR-0022 D3). */
    static Path inside(Path root, Path p, String what) throws HostSpec.Invalid, IOException {
        Path real;
        try {
            real = p.toRealPath();
        } catch (java.nio.file.NoSuchFileException e) {
            throw new HostSpec.Invalid("missing: " + what);
        }
        if (!real.startsWith(root) || real.equals(root)) throw new HostSpec.Invalid(what + " is outside the project");
        return real;
    }

    private static String version(byte[] packageJson) {
        try {
            var v = HostJson.parseResource(packageJson).path("version");
            return v.isTextual() ? v.textValue() : null;
        } catch (HostJson.Malformed e) {
            return null;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
