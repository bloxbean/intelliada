package com.bloxbean.intelliada.idea.joust.run;

import com.bloxbean.intelliada.idea.core.util.NodeType;
import com.bloxbean.intelliada.idea.joust.core.PlainText;
import com.bloxbean.intelliada.idea.joust.host.HostError;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.HostSession;
import com.bloxbean.intelliada.idea.joust.host.JoustHostService;
import com.bloxbean.intelliada.idea.joust.host.chain.BlockfrostApi;
import com.bloxbean.intelliada.idea.joust.host.chain.ChainReads;
import com.bloxbean.intelliada.idea.joust.host.chain.NetworkIdentity;
import com.bloxbean.intelliada.idea.configuration.model.RemoteNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR-005 M3.1b: one read-only run-panel session: a running, initialized dev host bound to one explicit node (D14), its
 * reverse reads answered by {@link ChainReads} from that node (D18), and a monotone {@code now} (D14b, I28). Nothing here
 * signs or submits.
 */
public final class JoustRunSession {

    private static final com.intellij.openapi.diagnostic.Logger LOG = com.intellij.openapi.diagnostic.Logger.getInstance(JoustRunSession.class);

    static final Duration CALL_TIMEOUT = Duration.ofSeconds(90);
    static final long BYTES_PER_CALL = 32L * 1024 * 1024;

    /**
     * A bound node: the configuration's id and the values bound from it, copied at Start (the stored configuration is
     * edited in place, so it is never compared with itself; M31B-CDX-15), its positive identity, and its API.
     */
    public record Binding(RemoteNode node, Bound bound, NetworkIdentity.Identity identity, BlockfrostApi api) {
        public Binding(RemoteNode node, NetworkIdentity.Identity identity, BlockfrostApi api) {
            this(node, Bound.of(node), identity, api);
        }

        /**
         * The binding's identity for host reuse (M31B-CDX-1): the node configuration, its endpoint, and the chain it
         * reached. Another configuration, endpoint or chain never shares a host.
         */
        public String key() {
            return bound.id() + "|" + api.base() + "|" + identity.chainKey();
        }
    }

    /** The configuration values a binding depends on, as they were when it was made. */
    public record Bound(String id, @Nullable String endpoint, @Nullable String magic, @Nullable NodeType type) {
        static Bound of(RemoteNode n) {
            return new Bound(n.getId(), n.getApiEndpoint(), n.getProtocolMagic(), n.getNodeType());
        }
    }

    /** Why a stored configuration no longer serves a binding, or null while it does. */
    static @Nullable String configChange(Bound bound, java.util.List<RemoteNode> stored) {
        RemoteNode now = stored.stream().filter(n -> java.util.Objects.equals(n.getId(), bound.id())).findFirst().orElse(null);
        if (now == null) return "the node configuration was removed";   // M31B-SEC-7
        return Bound.of(now).equals(bound) ? null : "the node configuration changed";
    }

    private final Binding binding;
    private final JoustHostService.Running running;
    /**
     * The clock of one host session: its {@code now} floor (I28) and the lock under which {@code now} is taken and the
     * call sent, shared by every panel session on that host (M31B-DES-6, M31B-CDX-18).
     */
    static final class Clock {
        final AtomicLong floor = new AtomicLong(-1);
    }

    private static final java.util.Map<HostSession, Clock> CLOCKS = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private final Clock clock;
    private final AtomicLong lastNow;

    JoustRunSession(Binding binding, JoustHostService.Running running) {
        this.binding = binding;
        this.running = running;
        this.clock = CLOCKS.computeIfAbsent(running.session(), k -> new Clock());
        this.lastNow = clock.floor;
        this.journal = JOURNALS.get(running.session());
    }

    // ---- D17: the journal of a host session (M3.3b1) ------------------------------------------------------------------

    /** The journal of each host session this IDE launched; a reused host keeps its own. */
    private static final java.util.Map<HostSession, JoustRunJournal> JOURNALS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private final @Nullable JoustRunJournal journal;

    /** Hosts this IDE started read-only, without the journal, and why (M33B1-FAB-1, -12): adopted read-only again. */
    private static final java.util.Map<HostSession, String> READ_ONLY =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Starts (or reuses) the module's host for a binding (D11, D17): a new host's chain history is classified first, so
     * {@code initialize} carries {@code restoring}, its reverse reads go through the settlement guard, and once its
     * catalog is verified it is restored from the journal. A reused host keeps the journal it was started with.
     * {@code store} overrides this user's journal (tests).
     */
    public static JoustRunSession start(JoustHostService service, java.nio.file.Path moduleDir, Binding b,
                                        @Nullable com.bloxbean.intelliada.idea.joust.journal.JournalStore store, Launcher launcher,
                                        java.util.function.Consumer<JoustHostService.Running> adopted) throws Exception {
        JoustHostService.Running seen = service.running(moduleDir);
        // The journal is optional while nothing is built (M33B1-FAB-1): a store IntelliAda cannot use (a linked or
        // foreign ~/.intelliada, a file system without directory sync) starts the host read-only, without it, and says
        // why when building is asked for. Views, listings and decoding work as before.
        JoustRunJournal fresh = null;
        String journalless = null;
        if (seen == null) {
            try {
                fresh = JoustRunJournal.open(b, moduleDir, store);
            } catch (com.bloxbean.intelliada.idea.joust.journal.JournalStore.StoreFailed unusable) {
                journalless = unusable.getMessage();
                LOG.warn("JOUST: starting the dev host without IntelliAda's journal: " + journalless);
            }
        }
        JoustHostService.Running r = null;
        boolean owned = false, done = false;
        try {
            ObjectNode init = fresh != null ? JoustRunJournal.initParams(b.identity(), fresh.restoring()) : initParams(b.identity());
            HostSession.Reads reads = fresh != null ? fresh.reads(reads(b)) : reads(b);
            r = launcher.launch(init, b.key(), reads);
            adopted.accept(r);
            // Reuse only of the host that was seen (M33B1-CDX-150): one launched meanwhile never opened its journal.
            if (journalless == null && fresh == null && (seen == null || r.session() != seen.session())) {
                service.stop(moduleDir);
                throw new NetworkIdentity.Refused("the dev host it was about to reuse stopped meanwhile; start it again");
            }
            // A host whose own start has not yet registered its journal is never adopted without it (M33B1-CDX-156); one
            // started read-only, without a journal, is adopted read-only again (M33B1-FAB-12).
            JoustRunJournal existing = JOURNALS.get(r.session());
            if (journalless == null && fresh == null && existing == null) journalless = READ_ONLY.get(r.session());
            if (journalless == null && fresh == null && (existing == null || !existing.ready())) {   // registered and started (M33B1-CDX-163)
                throw new NetworkIdentity.Refused("the dev host is still starting; try again in a moment");
            }
            if (fresh == null && seen == null && journalless != null && READ_ONLY.putIfAbsent(r.session(), journalless) == null) {
                HostSession ro = r.session();
                ro.onEnded(why -> READ_ONLY.remove(ro));
            }
            owned = fresh != null && JOURNALS.putIfAbsent(r.session(), fresh) == null;
            if (owned) {
                HostSession ended = r.session();
                ended.onEnded(why -> JOURNALS.remove(ended));   // no entry outlives its session (M33B1-CDX-35)
            }
            JoustRunSession made = new JoustRunSession(b, r);
            made.journalless = journalless;
            made.verifyCatalog();   // the host's catalog is the build's, or the host is stopped (M33A-CDX-2)
            if (owned) {
                // The model's margin is the one the host was initialized with (M33B1-DES-7).
                if (r.requested().path("time").path("settlementSlots").asLong(-1) != fresh.settlementSlots()) {
                    throw new NetworkIdentity.Refused("the dev host was initialized with another settlement margin than IntelliAda's journal");
                }
                synchronized (made.clock) {
                    fresh.resender(made::resend);   // #42: before the timer starts
                    fresh.started(r.session(), made.clock, made::checkBinding);
                }
            }
            done = true;
            return made;
        } finally {
            if (!done) {
                // Every startup failure releases the module's lock and its journal (M33B1-CDX-17).
                if (owned) {
                    JOURNALS.remove(r.session());
                    service.stop(moduleDir);
                }
            }
            if (fresh != null && (!owned || !done)) fresh.close();
        }
    }

    /**
     * Discards a body the host prepared that was never handed out (D17): checked against the host-table model, its
     * journal entry removed. A handed-out body is refused: chain evidence or expiry releases it (I30).
     */
    void discard(String reservation) throws Exception {
        if (journal == null) throw new NetworkIdentity.Refused(journalBlocks());
        synchronized (clock) {
            journal.discard(reservation);
        }
    }

    /** How a host is started or reused: {@link JoustHostService#start} from the panel, {@code launch} in tests. */
    @FunctionalInterface
    public interface Launcher {
        JoustHostService.Running launch(ObjectNode initialize, String binding, HostSession.Reads reads) throws Exception;
    }

    /**
     * A {@code prepare} or {@code publish} through the journal's bookkeeping (the deployment checked first): an unsigned
     * body the host reserved. Nothing is handed out or admitted here; M3.3b2's signing flow builds on it.
     */
    @org.jetbrains.annotations.ApiStatus.Internal   // unreachable from production in M3.3b1; reviewed in M3.3b2 (ADR-005 L43, #38)
    JsonNode build(String method, ObjectNode params) throws Exception {
        if (!method.equals("prepare") && !method.equals("publish")) throw new IllegalArgumentException(method);
        String blocked = journalBlocks();
        if (blocked != null) throw new NetworkIdentity.Refused(blocked);
        checkDeployment(method.equals("publish") ? params.path("contract").textValue() : params.path("call").path("contract").textValue());
        return call(method, params, true);
    }

    @Nullable JoustRunJournal journalForTests() {
        return journal;
    }

    /** Why building is blocked by the journal (D17's fences, a fenced host, an open restore), or null. */
    /** Why this host runs without the journal (the store could not be used; M33B1-FAB-1), or null. */
    private volatile @Nullable String journalless;

    @Nullable String journalBlocks() {
        if (journal == null && journalless != null) return "IntelliAda's journal cannot be used (" + journalless + "); building needs it";
        if (journal == null) return "this dev host was started without IntelliAda's journal; restart it from the run panel";
        return journal.buildingBlocked();
    }

    public Binding binding() {
        return binding;
    }

    public JoustHostService.Running running() {
        return running;
    }

    /**
     * Binds a node configuration (D14). M3.1b serves DevKit devnets: Yaci Store's Blockfrost-shaped API from the
     * configuration's endpoint, and its admin API on the same host at port 10000 (DevKit's default, until the node
     * configuration has its own admin field). Public networks come in M3.5; Yano once its read coverage is settled (G3.4).
     */
    public static Binding bind(RemoteNode node) throws NetworkIdentity.Refused, InterruptedException {
        return bind(node, null, () -> com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance().getRemoteNodes());
    }

    /**
     * Binds from the configuration values copied <b>before any request</b> (M31B-CDX-28): every client and identity
     * parameter comes from that copy, and the stored configuration is checked against it again once the identity reads
     * are done, so an edit made meanwhile refuses rather than binding one endpoint under another's values.
     * {@code adminBase} overrides DevKit's admin endpoint (tests).
     */
    static Binding bind(RemoteNode node, @Nullable String adminBase, java.util.function.Supplier<java.util.List<RemoteNode>> stored)
            throws NetworkIdentity.Refused, InterruptedException {
        Bound bound = Bound.of(node);
        NodeType t = bound.type();
        if (t == NodeType.BLOCKFROST_PREPROD || t == NodeType.BLOCKFROST_PREVIEW) return bindTestnet(node, bound, stored);   // M3.5
        if (t != NodeType.YaciDevKit && t != NodeType.LocalYaciDevKit) {
            throw new NetworkIdentity.Refused(t == NodeType.Yano
                    ? "Yano devnets are not served by the run panel yet (ADR-005 G3.4)"
                    : "the run panel serves Yaci DevKit devnets and Blockfrost preprod and preview");
        }
        String endpoint = bound.endpoint();
        if (endpoint == null || endpoint.isBlank()) throw new NetworkIdentity.Refused("the node configuration has no API endpoint");
        URI u = URI.create(endpoint.trim());
        String host = u.getHost();
        if (host == null || !(host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]"))) {
            throw new NetworkIdentity.Refused("a devnet endpoint must be on this machine (loopback)");
        }
        long magic = configuredMagic(bound.magic());
        BlockfrostApi api = new BlockfrostApi(endpoint.trim(), null, Duration.ofSeconds(10));
        JsonNode admin = adminDevnet(adminBase != null ? adminBase : u.getScheme() + "://" + host + ":10000");
        NetworkIdentity.Identity id = NetworkIdentity.devKit(api, admin, magic);
        String changed = configChange(bound, stored.get());
        if (changed != null) throw new NetworkIdentity.Refused(changed + " while it was being bound; start again");
        return new Binding(node, bound, id, api);
    }

    /** The devnet magic recorded in the node configuration; required, never defaulted (M31B-CDX-9). */
    static long configuredMagic(@Nullable String s) throws NetworkIdentity.Refused {
        if (s == null || s.isBlank()) throw new NetworkIdentity.Refused("the node configuration records no protocol magic");
        try {
            long m = Long.parseLong(s.trim());
            if (m < 0 || m > 0xFFFFFFFFL) throw new NumberFormatException();
            return m;
        } catch (NumberFormatException e) {
            throw new NetworkIdentity.Refused("the node configuration's protocol magic is not a 32-bit number");
        }
    }

    /** D14a (M3.5): whether the user turned on the run panel for public testnets. */
    static boolean testnetsAllowed() {
        try {
            return com.bloxbean.intelliada.idea.joust.settings.JoustToolsState.getInstance().getState().allowPublicTestnets;
        } catch (RuntimeException noApplication) {
            return false;
        }
    }

    static final String TESTNETS_OFF = "public testnets are off: turn on Settings | Tools | JOUST, \"Allow the JOUST run panel on public "
            + "testnets\"";

    /**
     * D14, D14a (M3.5): Blockfrost preprod (magic 1) or preview (magic 2), over HTTPS with the configuration's project id
     * (it stays in IntelliAda, D18), behind the opt-in; the provider's genesis must be the configured network's (I13).
     */
    private static Binding bindTestnet(RemoteNode node, Bound bound, java.util.function.Supplier<java.util.List<RemoteNode>> stored)
            throws NetworkIdentity.Refused, InterruptedException {
        if (!testnetsAllowed()) throw new NetworkIdentity.Refused(TESTNETS_OFF);
        long magic = bound.type() == NodeType.BLOCKFROST_PREPROD ? 1L : 2L;
        if (bound.magic() != null && !bound.magic().isBlank() && configuredMagic(bound.magic()) != magic) {
            throw new NetworkIdentity.Refused("the configuration's protocol magic is not " + (magic == 1 ? "preprod's (1)" : "preview's (2)"));
        }
        String endpoint = bound.endpoint() == null ? "" : bound.endpoint().trim();
        URI u;
        try {
            u = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new NetworkIdentity.Refused("the configuration's endpoint is not a URL");
        }
        if (!"https".equals(u.getScheme()) || u.getHost() == null) throw new NetworkIdentity.Refused("a public network's endpoint must be HTTPS");
        String projectId = node.getAuthKey();
        if (projectId == null || projectId.isBlank()) throw new NetworkIdentity.Refused("the Blockfrost configuration has no project id");
        BlockfrostApi api = new BlockfrostApi(endpoint, projectId.trim(), Duration.ofSeconds(20));
        NetworkIdentity.Identity id = NetworkIdentity.publicNetwork(api, magic);
        String changed = configChange(bound, stored.get());
        if (changed != null) throw new NetworkIdentity.Refused(changed + " while it was being bound; start again");
        return new Binding(node, bound, id, api);
    }

    private static @Nullable JsonNode adminDevnet(String base) throws InterruptedException {
        // The same capped, deadline-bounded client as every provider read (M31B-SEC-1, -SEC-2).
        try {
            JsonNode n = new BlockfrostApi(base, null, Duration.ofSeconds(10)).get("/local-cluster/api/admin/devnet",
                    System.nanoTime() + Duration.ofSeconds(10).toNanos(), 64 * 1024);
            return n != null && n.isObject() ? n : null;
        } catch (BlockfrostApi.Failed e) {
            return null;
        }
    }

    /** {@code initialize}'s parameters for a binding, without {@code build} (D11 step 7, D14b). */
    public static ObjectNode initParams(NetworkIdentity.Identity id) {
        ObjectNode n = HostJson.object();
        n.putArray("protocol").add(1);
        n.putObject("network").put("networkId", id.networkId()).put("protocolMagic", id.magic()).put("mainnet", false);
        n.putObject("clock").put("zeroSlot", id.zeroSlot()).put("zeroTimeMs", id.zeroTimeMs()).put("slotLengthMs", id.slotLengthMs());
        // D14b, from the one policy the journal also uses (M33B1-DES-7).
        n.putObject("time").put("maxTtlSlots", com.bloxbean.intelliada.idea.joust.journal.TimePolicy.maxTtlSlots(id))
                .put("settlementSlots", com.bloxbean.intelliada.idea.joust.journal.TimePolicy.settlementSlots(id.networkClass()))
                .put("maxNowAheadSlots", com.bloxbean.intelliada.idea.joust.journal.TimePolicy.MAX_NOW_AHEAD);
        n.putObject("limits").put("callDeadlineMs", 60000).put("readsPerCall", 256).put("readBytesPerCall", BYTES_PER_CALL);
        n.put("restoring", false);
        return n;
    }

    /** The reverse-read answerer for a binding. */
    public static HostSession.Reads reads(Binding b) {
        return new ChainReads(b.api().copy(), b.identity().networkId(), BYTES_PER_CALL);
    }

    /** {@code max(previous now, the bound node's tip slot)}: never decreasing within the session (I28). */
    /** The tip the last {@link #now()} read, before the monotone clock: what a build is checked against (M33B1-CDX-126). */
    private final java.util.concurrent.atomic.AtomicLong lastTip = new java.util.concurrent.atomic.AtomicLong(-1);

    long now() throws Exception {
        long tip = tipSlot(binding.api().get("/blocks/latest"));
        // A chain far below the session's now (a rewind, even with an empty journal; M33B1-CDX-34): the host would refuse
        // every read as nowImplausible, so it is stopped and must be started again. D14: first a transient read, re-read
        // until three readings span at least 10 s (M33B1-DES-12); a recovered reading is used instead.
        long floor = lastNow.get();
        long ahead = com.bloxbean.intelliada.idea.joust.journal.TimePolicy.MAX_NOW_AHEAD;
        if (floor >= 0 && floor - tip > ahead) {
            long since = System.nanoTime();
            int reads = 1;
            while (reads < 3 || System.nanoTime() - since < 10_000_000_000L) {
                Thread.sleep(2_000);
                tip = tipSlot(binding.api().get("/blocks/latest"));
                reads++;
                if (floor - tip <= ahead || reads > 12) break;
            }
        }
        if (floor >= 0 && floor - tip > ahead) {
            // A chain this host cannot follow: it is stopped; a restart restores its transactions from the chain.
            // Fenced and stopped whatever the write does (M33B1-CDX-79).
            try {
                if (journal != null) journal.clockRewound(tip, "the chain went back to slot " + tip + ", far below a session's now");
            } finally {
                stopHost();
            }
            throw new NetworkIdentity.Refused("the chain went back to slot " + tip + ", far below this session's now (" + floor
                    + "); the dev host was stopped. Start it again");
        }
        lastTip.set(tip);   // the chain as read, apart from the host's monotone clock (M33B1-CDX-126)
        return monotone(lastNow, tip);
    }

    /**
     * The tip's slot, validated as reverse reads validate it (a non-negative JSON integer) before it can raise the
     * floor; anything else withholds the call (M31B-CDX-33).
     */
    static long tipSlot(@Nullable JsonNode tip) throws BlockfrostApi.Failed {
        JsonNode slot = tip == null ? null : tip.get("slot");
        if (slot == null || !slot.isIntegralNumber() || !slot.canConvertToLong() || slot.longValue() < 0) {
            throw new BlockfrostApi.Failed("the node has no readable tip");
        }
        return slot.longValue();
    }

    /** {@code max(floor, tip)}, raising the floor: an older tip yields the previous {@code now} (I28). */
    static long monotone(AtomicLong floor, long tipSlot) {
        return floor.accumulateAndGet(tipSlot, Math::max);
    }

    Clock clockForTests() {
        return clock;
    }

    /**
     * One call: the binding is re-checked (the node configuration and the chain it reached; a change stops the host,
     * M31B-CDX-1), then {@code now} is taken and the call dispatched under one lock, so calls reach the host in the order
     * their {@code now} was taken (M31B-CDX-6).
     */
    private JsonNode call(String method, ObjectNode params, boolean withNow) throws Exception {
        synchronized (clock) {
            checkBinding();   // under the lock, so no call is sent after a change was seen (M31B-CDX-15)
            if (withNow) {
                ObjectNode p = HostJson.object().put("now", now());
                p.setAll(params);
                params = p;
            }
            lastRequest = params;   // the exact parameters sent: the checker's request (D13, ADR5-CDX-1)
            if (journal == null) return running.session().call(method, params, CALL_TIMEOUT, () -> false);
            // D17: settlement before the call when anything is live; the call's read tips go to the host-table model.
            journal.beforeCall(method, params.path("now").asLong(0), lastTip.get());
            // The host call alone in the try; the journal step once, with the outcome (M33B1-DES-11).
            JsonNode r = null;
            String error = null;
            Exception failure = null;
            try {
                r = running.session().call(method, params, CALL_TIMEOUT, () -> false);
            } catch (HostError e) {
                error = e.kind() + "/" + e.code();
                failure = e;
            } catch (Exception e) {
                error = "transport";
                failure = e;
            }
            journal.afterCall(method, r, error);
            if (failure != null) throw failure;
            return r;
        }
    }

    /** Refuses (and stops the host) when the node configuration or the chain behind it changed since binding. */
    void checkBinding() throws Exception {
        String why = configChange(binding.bound(),
                com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance().getRemoteNodes());
        if (why == null && binding.identity().networkClass() == NetworkIdentity.NetworkClass.DEVNET) {
            JsonNode b1;
            try {
                b1 = binding.api().get("/blocks/1");
            } catch (BlockfrostApi.Failed e) {
                throw new NetworkIdentity.Refused("block 1 of the node could not be read (" + e.getMessage() + "); the call was not sent");
            }
            why = blockOne(binding.identity(), b1);
        }
        if (why != null) {
            running.session().close();
            running.started().stop();
            throw new NetworkIdentity.Refused(why + "; the host was stopped. Start it again to bind the new network");
        }
    }

    /**
     * Block 1's verdict for a devnet binding: null while it is the bound chain's, "recreated" for a valid different hash
     * (D14). Anything else (absent, no or a malformed hash) withholds the call without stopping the host (M31B-CDX-26).
     */
    static @Nullable String blockOne(NetworkIdentity.Identity id, @Nullable JsonNode b1) throws NetworkIdentity.Refused {
        String h = b1 == null ? null : b1.path("hash").textValue();
        if (h == null || !h.matches("[0-9a-f]{64}")) {
            throw new NetworkIdentity.Refused("block 1 of the node is unavailable; the call was not sent");
        }
        return id.chainKey().endsWith("-" + h) ? null : "the devnet behind the node was recreated";
    }

    // ---- D13: what IntelliAda derives itself, checked against the host (M33A-CDX-1, -CDX-2) ------------------------------

    private final java.util.Map<String, com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Anchors> anchors =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> deploymentChecked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Why this session cannot sign (read-only use continues), accumulated; empty when it can (M33A-CDX-12, -DES-13). */
    private final java.util.Set<String> signingDisabled = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** The feature version of the JVM the host was launched with, as read at launch (M33A-CDX-30). */
    int javaFeature() throws NetworkIdentity.Refused {
        int f = running.javaFeature();
        if (f < 9) throw new NetworkIdentity.Refused("the launch JDK is unknown");
        return f;
    }

    /** Why the session cannot sign, or null; views, listings and decoding work either way (D11 step 4). */
    public @Nullable String signingDisabled() {
        synchronized (signingDisabled) {
            java.util.List<String> why = new java.util.ArrayList<>(signingDisabled);
            String j = journalBlocks();
            if (j != null) why.add(j);
            return why.isEmpty() ? null : "read-only: " + String.join("; ", why);
        }
    }

    /** Tests: contracts whose anchors are made unavailable, to drive the read-only path live (M33A-DES-20). */
    final java.util.Set<String> unanchorableForTests = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The contract's anchors, derived from the verified snapshot (never from the host). */
    public com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Anchors anchors(String contract) throws Exception {
        if (unanchorableForTests.contains(contract)) throw new com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused("made unavailable by a test");
        var a = anchors.get(contract);
        if (a == null) {
            a = running.build().derive(contract, binding.identity().networkId());
            anchors.put(contract, a);
        }
        return a;
    }

    void anchorsForTests(String contract, com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Anchors a) {
        anchors.put(contract, a);
    }

    /**
     * Checks a deployment reply against the derived one whenever anchors are available: every reply, the Deployment
     * button's included (M33A-CDX-14); a difference stops the host and refuses (I24).
     */
    private JsonNode checked(String contract, JsonNode dep) throws Exception {
        com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Anchors a;
        if (running.build() instanceof com.bloxbean.intelliada.idea.joust.verifier.NpmBuildAnchors npm
                && binding.identity().networkId() == 0) {
            npm.provisionalVerifiers(dep);   // M3B-FAB-48: only for an npm JOUST no reviewed set matches
        }
        try {
            a = anchors(contract);
        } catch (com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused | NetworkIdentity.Refused unanchored) {
            signingDisabled.add(contract + " cannot be anchored: " + unanchored.getMessage());
            return dep;   // read-only use continues; nothing is signed without anchors
        }
        String why = com.bloxbean.intelliada.idea.joust.verifier.JoustDeployment.check(a, dep);
        if (why != null) {
            stopHost();
            throw new NetworkIdentity.Refused(why + "; the host was stopped");
        }
        deploymentChecked.add(contract);
        return dep;
    }

    /** Before any prerequisites, publish or prepare: the deployment, checked (the cache only spares a request). */
    void checkDeployment(String contract) throws Exception {
        if (deploymentChecked.contains(contract)) return;
        deployment(contract);
        if (!deploymentChecked.contains(contract)) {
            String why = signingDisabled();
            throw new NetworkIdentity.Refused(why != null ? why : contract + " cannot be anchored");
        }
    }

    /**
     * Checks {@code initialize}'s contract catalog against the snapshot (M33A-CDX-2): the host's own discovery rule
     * (the first copy of each {@code META-INF/joust/*.json} with {@code x-joust}), the same names, each entry's status
     * (parameterized: {@code unsupported:"params"}, otherwise {@code served:true}) and script hashes. A contract that
     * cannot be anchored disables signing only; an established conflict stops the host. Any failure to verify releases
     * the host too (M33A-CDX-22).
     */
    public void verifyCatalog() throws Exception {
        Catalog c;
        try {
            c = catalog(running.initialize(), running.build(), binding.identity().networkId());
        } catch (Exception e) {
            stopHost();
            throw e;
        }
        if (c.conflict() != null) {
            stopHost();
            throw new NetworkIdentity.Refused(c.conflict() + "; the host was stopped");
        }
        signingDisabled.addAll(c.unanchored());
        // L31 (M33A-DES-13): signing and export take only a build whose signing gate passed: a reviewed JOUST, every
        // contract anchored, the verifiers from the reviewed set. Views, listings and decoding work either way.
        if (c.unanchored().isEmpty()) {
            String why;
            try {
                var gate = running.build().gate(running.initialize(), binding.identity().networkId());
                why = gate.maySign() ? null : gate.why().startsWith("read-only: ") ? gate.why().substring(11) : gate.why();
            } catch (RuntimeException e) {
                why = "the signing gate could not be evaluated: " + e.getClass().getSimpleName();   // M3B-FAB-50
            }
            // M3B-FAB-48 (the maintainer's choice): on devnets and testnets any gate refusal (an unreviewed JOUST, a
            // shadowing class-path entry, a gate that could not be evaluated; M3B-FAB-52) is a warning, and every
            // transaction of the session goes through the review; IntelliAda's own anchors and the checker still apply.
            // Mainnet (M5) stays read-only.
            if (why != null) {
                if (binding.identity().networkClass() == NetworkIdentity.NetworkClass.MAINNET) signingDisabled.add(why);
                else unreviewed = why;
            }
        }
    }

    private volatile @Nullable String unreviewed;

    /** Why this session's JOUST is not a reviewed one (devnets and testnets sign anyway, with the review), or null. */
    public @Nullable String unreviewedJoust() {
        return unreviewed;
    }

    /** A catalog comparison: a conflict (stop the host), or contracts that cannot be anchored (no signing). */
    record Catalog(@Nullable String conflict, java.util.List<String> unanchored) {
    }

    static @Nullable String catalogDifference(JsonNode initialize, com.bloxbean.intelliada.idea.joust.host.HostSnapshot snapshot,
                                              int networkId, int javaFeature) {
        return catalog(initialize, snapshot, networkId, javaFeature).conflict();
    }

    static Catalog catalog(JsonNode initialize, com.bloxbean.intelliada.idea.joust.host.HostSnapshot snapshot, int networkId,
                           int javaFeature) {
        return catalog(initialize, com.bloxbean.intelliada.idea.joust.verifier.BuildAnchors.gradle(null, snapshot, javaFeature), networkId);
    }

    static Catalog catalog(JsonNode initialize, com.bloxbean.intelliada.idea.joust.verifier.BuildAnchors build, int networkId) {
        java.util.Map<String, JsonNode> listed = new java.util.HashMap<>();
        for (JsonNode c : initialize.path("contracts")) {
            String n = c.path("name").textValue();
            if (n == null || listed.put(n, c) != null) return new Catalog("the host lists a contract twice or without a name", java.util.List.of());
        }
        // The host's discovery rule (M33A-CDX-15), shared with the signing gate.
        java.util.Set<String> described;
        try {
            described = new java.util.HashSet<>(build.describedContracts());
        } catch (com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused r) {
            return new Catalog(r.getMessage(), java.util.List.of());
        }
        if (!listed.keySet().equals(described)) {
            return new Catalog("the host's contracts " + new java.util.TreeSet<>(listed.keySet()) + " are not the build's "
                    + new java.util.TreeSet<>(described), java.util.List.of());
        }
        java.util.List<String> unanchored = new java.util.ArrayList<>();
        for (var e : listed.entrySet()) {
            JsonNode entry = e.getValue();
            // Each fact as soon as its evidence exists (M33A-CDX-28, -CDX-37). First the status, from the description
            // alone (as the host resolves it), before any script is resolved.
            boolean params;
            try {
                params = build.description(e.getKey()).path("x-joust").has("params");
            } catch (com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused m) {
                return new Catalog("the build's description of " + e.getKey() + " cannot be read", java.util.List.of());
            }
            JsonNode served = entry.get("served"), unsupported = entry.get("unsupported");
            if (unsupported != null && (!unsupported.isTextual() || unsupported.textValue().isEmpty())) {
                // Protocol 1: a non-empty string (M33A-CDX-38).
                return new Catalog("the host reports " + e.getKey() + " with a malformed unsupported reason", java.util.List.of());
            }
            boolean both = served != null && unsupported != null;
            if (params) {
                if (served != null || unsupported == null || !"params".equals(unsupported.textValue())) {
                    return new Catalog("the host reports parameterized " + e.getKey() + " as served=" + served + ", unsupported=" + unsupported,
                            java.util.List.of());
                }
            } else if (both || (served == null && unsupported == null) || (served != null && !(served.isBoolean() && served.booleanValue()))) {
                return new Catalog("the host reports " + e.getKey() + "'s status as served=" + served + ", unsupported=" + unsupported,
                        java.util.List.of());
            } else if (unsupported != null && "params".equals(unsupported.textValue())) {
                return new Catalog("the host reports " + e.getKey() + " as parameterized; its description is not", java.util.List.of());
            } else if (unsupported != null) {
                unanchored.add(e.getKey() + " is not served by this host (" + unsupported.textValue() + ")");
            }
            // Then the script hash, from the contract's own script, even when a shared verifier cannot be anchored.
            com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.ContractScript cs;
            try {
                cs = build.contractScript(e.getKey());
            } catch (com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused r) {
                unanchored.add(e.getKey() + " cannot be anchored: " + r.getMessage());
                continue;
            }
            try {
                build.derive(e.getKey(), networkId);
            } catch (com.bloxbean.intelliada.idea.joust.verifier.JoustAnchors.Refused r) {
                unanchored.add(e.getKey() + " cannot be anchored: " + r.getMessage());
            }
            String h = cs.hash();
            ObjectNode want = HostJson.object();
            if (params) {
                want.put("unapplied", h);
            } else {
                want.put("spend", h).put("mint", h);
                JsonNode x = cs.description().path("x-joust");
                if (x.path("stakeSelf").asBoolean(false) || x.has("purposes")) want.put("stake", h);
            }
            if (!want.equals(entry.get("scriptHashes"))) {
                return new Catalog("the host reports " + e.getKey() + "'s script hashes as " + entry.get("scriptHashes")
                        + ", the build's are " + want, java.util.List.of());
            }
        }
        return new Catalog(null, java.util.List.copyOf(unanchored));
    }

    private void stopHost() {
        running.session().close();
        running.started().stop();
    }

    public JsonNode describe(String contract) throws Exception {
        return call("describe", HostJson.object().put("contract", contract), false);
    }

    public JsonNode deployment(String contract) throws Exception {
        // The reply is validated under the session lock, so no other call is sent between a conflicting reply and the
        // host being stopped (M33A-CDX-31).
        synchronized (clock) {
            return checked(contract, call("deployment", HostJson.object().put("contract", contract), true));
        }
    }

    // ---- signing and submission (M3.3b2) -------------------------------------------------------------------------------

    /** The exact parameters of the last forward call (its {@code now} included), read under the call lock. */
    private @Nullable ObjectNode lastRequest;

    // ---- test hooks (package-private; FAB-34): checkerInputForTests, checkerForTests, unreachableForTests ----------------

    /** Tests: sees each checker input as sent to the checker's stdin (I10's canary search; FAB-25). */
    static volatile java.util.function.@Nullable Consumer<String> checkerInputForTests;

    /** Tests: the checker to run instead of the plugin's bundled one (a test JVM is not the IDE's JBR 25). */
    static volatile com.bloxbean.intelliada.idea.joust.verifier.@Nullable JoustChecker checkerForTests;

    /** The default largest fee IntelliAda signs (D14b: 3 ADA); the user's setting replaces it, up to {@link #FEE_CEILING}. */
    public static final long MAX_FEE = 3_000_000;
    /** D14b's hard ceiling: 10 ADA. */
    public static final long FEE_CEILING = 10_000_000;

    /** D14b: the user's largest fee, in lovelace. */
    static long maxFee() {
        try {
            long v = com.bloxbean.intelliada.idea.joust.settings.JoustToolsState.getInstance().getState().maxFeeLovelace;
            return v > 0 ? Math.min(v, FEE_CEILING) : MAX_FEE;
        } catch (RuntimeException noApplication) {
            return MAX_FEE;
        }
    }

    /** The review modal's decision (D13): true signs and submits; false declines (the body is discarded). */
    @FunctionalInterface
    public interface Reviewer {
        boolean approve(com.bloxbean.intelliada.idea.joust.review.JoustReview.Summary summary) throws Exception;

        /** The review when the session's JOUST is unreviewed (M3B-FAB-48): never skipped by the settings. */
        default boolean approveUnreviewed(com.bloxbean.intelliada.idea.joust.review.JoustReview.Summary summary) throws Exception {
            return approve(summary);
        }
    }

    private volatile @Nullable Reviewer reviewer;

    /** The panel's review (M3.3b3): consulted for every transaction this session signs, after the checker accepts it. */
    public void reviewer(@Nullable Reviewer r) {
        reviewer = r;
    }

    /**
     * A submitted transaction: its id, the host's reservation, the instance it creates or acts on, and the owned object
     * it creates or acts on (each or null).
     */
    public record Submitted(String txHash, String reservation, @Nullable String instance, @Nullable String object) {
    }

    /**
     * Builds, checks, signs and submits one transaction (D13, I11, I25, I30; M3.3b2). In order, under the call lock:
     * <ol>
     *   <li>signing must be possible on this session (the signing gate passed, no read-only reason, the journal open);</li>
     *   <li>the host builds it ({@code prepare} or {@code publish}, after the deployment check);</li>
     *   <li>JOUST's reference checker accepts it, with inputs IntelliAda reads from the node itself;</li>
     *   <li>it is signed by splicing, with every key the body requires (the caller's and the chosen co-signers');</li>
     *   <li>it is journaled (awaiting approval: not yet handed out), submitted through the bound node, and recorded as
     *   submitted. A node's refusal discards it (it was never handed out); an unknown outcome keeps it submitted, so it
     *   is settled or expires on the chain's evidence (I30).</li>
     * </ol>
     * Returns null when a {@code publish} had nothing to publish. Any refusal before submission discards the body.
     */
    @org.jetbrains.annotations.ApiStatus.Internal   // the panel's write path wires it in M3.3b3
    public @Nullable Submitted submit(String method, ObjectNode params, String callerId, java.util.List<String> coSignerIds) throws Exception {
        return (Submitted) handOut(method, params, callerId, coSignerIds, false);
    }

    /** An exported, unsigned transaction (D14a): its id, reservation, CBOR, the keys it needs, validity, and instance. */
    public record Exported(String txHash, String reservation, String unsignedCbor, java.util.List<String> requiredKeys, long validTo,
                           @Nullable String instance) {
    }

    /**
     * D14a's <b>Export unsigned transaction</b> (M3.5): built, checked by JOUST's checker and reviewed exactly as for
     * {@link #submit}, then journaled as exported (I25) instead of signed. It is released only by chain evidence or
     * expiry (I30): whoever holds it may submit it. {@link #importWitnesses} signs and submits it here.
     */
    @org.jetbrains.annotations.ApiStatus.Internal
    public Exported exportUnsigned(ObjectNode params, String callerId, java.util.List<String> coSignerIds) throws Exception {
        return (Exported) handOut("prepare", params, callerId, coSignerIds, true);
    }

    private @Nullable Object handOut(String method, ObjectNode params, String callerId, java.util.List<String> coSignerIds, boolean export)
            throws Exception {
        synchronized (clock) {
            String gate = signingDisabled();
            if (gate != null) throw new NetworkIdentity.Refused("signing is not possible on this session: " + gate);
            // I13 at signing: the class's opt-in is on now (D14a); mainnet waits for M5.
            switch (binding.identity().networkClass()) {
                case MAINNET -> throw new NetworkIdentity.Refused("the run panel does not sign on mainnet (ADR-005 M5)");
                case TESTNET -> {
                    if (!testnetsAllowed()) throw new NetworkIdentity.Refused(TESTNETS_OFF);
                }
                default -> {
                }
            }
            if (journal == null) throw new NetworkIdentity.Refused(journalBlocks());
            if (unreviewed != null && reviewer == null) {
                throw new NetworkIdentity.Refused("this JOUST is not one IntelliAda was reviewed against (" + unreviewed
                        + "); its transactions are signed only through the review");
            }
            String contract = method.equals("publish") ? params.path("contract").textValue() : params.path("call").path("contract").textValue();
            JsonNode result = build(method, params);
            ObjectNode request = lastRequest;
            if (method.equals("publish") && (result == null || result.isNull())) return null;   // already published
            JsonNode prepared = result.path("prepared");
            String reservation = prepared.path("reservation").textValue();
            boolean handedOut = false;
            try {
                var anchors = anchors(contract);
                var node = new com.bloxbean.intelliada.idea.joust.host.chain.NodeChain(binding.api().copy(), binding.identity().networkId());
                ObjectNode input = com.bloxbean.intelliada.idea.joust.verifier.JoustCheckInput.assemble(method, request, anchors,
                        binding.identity().networkId(), maxFee(), result, node);
                var checker = checkerForTests != null ? checkerForTests : com.bloxbean.intelliada.idea.joust.verifier.JoustChecker.bundled();
                var seeInput = checkerInputForTests;
                if (seeInput != null) seeInput.accept(HostJson.MAPPER.writeValueAsString(input));
                var verdict = checker.check(input);
                if (verdict instanceof com.bloxbean.intelliada.idea.joust.verifier.JoustChecker.Refused r) {
                    throw new NetworkIdentity.Refused("JOUST's checker refused the transaction: " + r.why());
                }
                String cbor = prepared.path("cbor").asText("").toLowerCase(java.util.Locale.ROOT);
                var tx = com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(cbor);
                var body = com.bloxbean.intelliada.idea.joust.tx.TxCbor.body(tx);
                var required = com.bloxbean.intelliada.idea.joust.sign.JoustSigner.requiredKeys(body, node::address);
                // FAB-26: the signers' key hashes from their addresses first; a key the body needs and IntelliAda does not
                // hold refuses before any review, and private keys are read only after approval.
                java.util.Map<String, String> names = new java.util.LinkedHashMap<>();
                java.util.List<String> ids = new java.util.ArrayList<>(java.util.List.of(callerId));
                ids.addAll(coSignerIds);
                var accounts = com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance();
                var mine = signers();
                for (String id : ids) {
                    var e = mine.stream().filter(a -> a.id.equals(id)).findFirst()
                            .orElseThrow(() -> new NetworkIdentity.Refused(id + " is not an account of this network"));
                    String key = com.bloxbean.intelliada.idea.joust.sign.JoustSigner.paymentKey(e.address);
                    if (key != null) names.putIfAbsent(key, id);
                }
                java.util.Set<String> missing = new java.util.LinkedHashSet<>(required);
                missing.removeAll(names.keySet());
                if (!export && !missing.isEmpty()) {   // an export is signed elsewhere
                    throw new NetworkIdentity.Refused("the transaction needs a signature from a key IntelliAda does not hold ("
                            + String.join(", ", missing) + "); choose that account as a co-signer");
                }
                Reviewer review = reviewer;
                if (review != null && unreviewed != null) {
                    Reviewer always = review;
                    String why = unreviewed;
                    review = s -> always.approveUnreviewed(s.noted("This JOUST is not one IntelliAda was reviewed against (" + why + ")."));
                }
                if (review != null) {
                    java.util.Set<String> scripts = new java.util.HashSet<>(java.util.List.of(anchors.contract().hash(), anchors.outputVerifier().hash()));
                    if (anchors.mapVerifier() != null) scripts.add(anchors.mapVerifier().hash());
                    String callerAddress = method.equals("publish") ? params.path("address").asText("")
                            : params.path("call").path("address").asText("");
                    com.bloxbean.intelliada.idea.joust.review.JoustReview.Summary summary;
                    try {
                        summary = com.bloxbean.intelliada.idea.joust.review.JoustReview.of(label(method, params), cbor, callerAddress,
                                scripts, names, required, node::output);
                    } catch (com.bloxbean.intelliada.idea.joust.review.JoustReview.Unreadable u) {
                        java.util.List<String> who = new java.util.ArrayList<>();
                        for (String k : required) who.add(names.getOrDefault(k, "key " + k));
                        summary = com.bloxbean.intelliada.idea.joust.review.JoustReview.reduced(label(method, params), body.txHash(),
                                body.validFrom(), body.validTo(), who, u.getMessage());
                    }
                    if (!review.approve(summary)) throw new NetworkIdentity.Refused("declined in the review");
                }
                if (export) {
                    var entry = new com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry(reservation, body.txHash(), cbor,
                            body.validFrom(), body.validTo(), com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.approvalPending,
                            binding.node().getId(), com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared, null, null,
                            java.util.List.of(), label(method, params) + " (exported)");
                    long tip = lastTip.get();
                    journal.admit(entry, tip, request.path("now").asLong(tip));   // I25: journaled before it leaves IntelliAda
                    journal.handedOut(reservation, com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.exported);
                    handedOut = true;
                    String inst = prepared.path("instance").textValue();
                    if ("init".equals(params.path("call").path("kind").textValue()) && inst != null) {
                        recordInstance(contract, inst, body.txHash(), label(method, params));
                    }
                    return new Exported(body.txHash(), reservation, cbor, java.util.List.copyOf(required), body.validTo(), inst);
                }
                java.util.List<com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.SigningKey> keys = new java.util.ArrayList<>();
                String signed;
                try {
                    for (String id : ids) keys.add(accounts.signingKey(id, binding.identity().networkClass()));
                    signed = com.bloxbean.intelliada.idea.joust.sign.JoustSigner.sign(cbor, keys, required);
                } finally {
                    for (var k : keys) java.util.Arrays.fill(k.privateKey(), (byte) 0);   // FAB-21: cleared once signed
                }
                // The signed transaction is journaled (D17: "as handed out"), so it can be sent again (#42); its id is the body's.
                var entry = new com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry(reservation, body.txHash(), signed,
                        body.validFrom(), body.validTo(), com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.approvalPending,
                        binding.node().getId(), com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared, null, null,
                        java.util.List.of(), label(method, params));
                long tip = lastTip.get(), sentNow = request.path("now").asLong(tip);
                journal.admit(entry, tip, sentNow);   // I25: journaled before it leaves IntelliAda
                // Recorded as submitted before it is sent: a crash after the send keeps its inputs held (I30).
                journal.handedOut(reservation, com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.submitted);
                handedOut = true;
                String held = "its inputs stay reserved until it lands or expires (about slot " + (body.validTo() + journal.settlementSlots()) + ")";
                String id = null;
                byte[] bytes = java.util.HexFormat.of().parseHex(signed);
                for (int attempt = 1; id == null; attempt++) {
                    try {
                        id = post(bytes);
                    } catch (com.bloxbean.intelliada.idea.joust.host.chain.BlockfrostApi.NodeRefused refused) {
                        if (attempt > 1) {
                            // An earlier attempt may have reached the node: a 4xx now can mean it is already taken (#42).
                            throw new NetworkIdentity.Refused(refused.getMessage() + ". An earlier attempt may have reached the node, so "
                                    + held + "; IntelliAda settles it from the chain");
                        }
                        String notReleased = null;
                        try {
                            journal.nodeRefused(reservation);   // the node never took it: its inputs are released
                        } catch (Exception kept) {
                            notReleased = kept.getMessage();
                        }
                        String outcome = notReleased == null ? "; its inputs are released" : "; " + held + " (" + notReleased + ")";
                        // D15 (M3.3b4): the ledger says a credential this body registers is registered already. That is
                        // registration evidence: the host is told, so the publication is built again without it.
                        // Only credentials this body itself registers count (FAB-31): node text never speaks for others.
                        java.util.List<String> known = new java.util.ArrayList<>();
                        for (String c : alreadyRegistered(refused.body())) {
                            if (body.publishes().contains("stakeRegistration:" + c)) known.add(c);
                        }
                        if (!known.isEmpty()) {
                            String notTold = null;
                            for (String credential : known) {
                                ObjectNode evidence = HostJson.object().put("txHash", body.txHash())
                                        .put("message", PlainText.literal(refused.getMessage(), 2_000));
                                ObjectNode reg = HostJson.object().put("credential", credential);
                                reg.set("evidence", evidence);
                                try {
                                    call("registered", reg, false);
                                } catch (Exception hostRefused) {
                                    notTold = hostRefused.getMessage() == null ? hostRefused.getClass().getSimpleName() : hostRefused.getMessage();
                                }
                            }
                            if (notTold != null) {   // the node's refusal stays the message (FAB-31)
                                throw new NetworkIdentity.Refused(refused.getMessage() + outcome + " (the dev host was not told the credential is "
                                        + "registered: " + notTold + ")");
                            }
                            throw new AlreadyRegistered("the node reports " + String.join(", ", known) + " registered already; the dev host "
                                    + "was told" + outcome + "; try again", known);
                        }
                        throw new NetworkIdentity.Refused(refused.getMessage() + outcome);
                    } catch (com.bloxbean.intelliada.idea.joust.host.chain.BlockfrostApi.Failed unknown) {
                        if (attempt >= SUBMIT_ATTEMPTS) {
                            throw new NetworkIdentity.Refused("the submission's outcome is unknown (" + unknown.getMessage() + "); "
                                    + held + ". IntelliAda keeps sending it while it is valid and settles it from the chain");
                        }
                        try {
                            Thread.sleep(1_000L * attempt);
                        } catch (InterruptedException cancelled) {
                            Thread.currentThread().interrupt();
                            throw new NetworkIdentity.Refused("the submission was cancelled; its outcome is unknown, so " + held);
                        }
                    } catch (InterruptedException cancelled) {
                        Thread.currentThread().interrupt();
                        throw new NetworkIdentity.Refused("the submission was cancelled; its outcome is unknown, so " + held
                                + ". IntelliAda keeps sending it while it is valid and settles it from the chain");
                    }
                }
                if (!id.equals(body.txHash())) {
                    throw new NetworkIdentity.Refused("the node answered another transaction id (" + id + ") than the transaction's");
                }
                String createdInstance = prepared.path("instance").textValue();
                if (method.equals("prepare") && "init".equals(params.path("call").path("kind").textValue()) && createdInstance != null) {
                    recordInstance(contract, createdInstance, body.txHash(), label(method, params));
                }
                return new Submitted(body.txHash(), reservation, createdInstance, prepared.path("object").textValue());
            } catch (Exception refused) {
                boolean interrupted = refused instanceof InterruptedException || Thread.interrupted();
                try {
                    if (handedOut) throw refused;   // its message says what happens to the inputs
                    // Refused before it was handed out: the body is discarded, and the message says whether that worked
                    // (FAB-19).
                    String notDiscarded = discardQuietly(reservation);
                    String outcome = notDiscarded == null ? "; nothing was submitted, and its inputs are released"
                            : "; nothing was submitted, but its inputs stay reserved by the dev host until it expires (" + notDiscarded + ")";
                    if (refused instanceof HostError) throw refused;   // the build itself failed: no body
                    String why = refused.getMessage() == null ? refused.getClass().getSimpleName() : refused.getMessage();   // FAB-27
                    throw new NetworkIdentity.Refused(why + outcome, refused);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * D15 (M3.3b4): a submission the ledger refused because a script credential it registers is registered already. The
     * host was given that refusal as registration evidence; Deploy builds the publication again.
     */
    public static final class AlreadyRegistered extends Exception {
        private final java.util.List<String> credentials;

        AlreadyRegistered(String why, java.util.List<String> credentials) {
            super(why, null, false, false);
            this.credentials = java.util.List.copyOf(credentials);
        }

        public java.util.List<String> credentials() {
            return credentials;
        }
    }

    private static final java.util.regex.Pattern REGISTERED_ALREADY = java.util.regex.Pattern.compile(
            "StakeKeyRegisteredDELEG \\(ScriptHashObj \\(ScriptHash \\\\*\"([0-9a-f]{56})\\\\*\"");

    /** The script credentials a ledger refusal reports as registered already (Conway's {@code StakeKeyRegisteredDELEG}). */
    static java.util.List<String> alreadyRegistered(@Nullable String nodeMessage) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (nodeMessage == null) return out;
        var m = REGISTERED_ALREADY.matcher(nodeMessage);
        while (m.find()) if (!out.contains(m.group(1))) out.add(m.group(1));
        return out;
    }

    /**
     * D14a's <b>Import witness set</b> (M3.5): signs and submits an exported transaction. Only vkey witnesses are taken
     * (key 0), each verified against the body hash and belonging to a key the body requires; IntelliAda adds its own
     * witness for each remaining required key it holds ({@code signerIds}); every required key must then be covered. The
     * witnesses are spliced (the id must not change), the signed transaction journaled, and submitted. A node refusal
     * keeps the body (it was handed out: someone else may have submitted it; I30).
     *
     * @param witnessSets each as CBOR hex or a TextEnvelope JSON ({@code cborHex})
     */
    @org.jetbrains.annotations.ApiStatus.Internal
    public Submitted importWitnesses(String txHash, java.util.List<String> witnessSets, java.util.List<String> signerIds) throws Exception {
        synchronized (clock) {
            String gate = signingDisabled();
            if (gate != null) throw new NetworkIdentity.Refused("signing is not possible on this session: " + gate);
            if (journal == null) throw new NetworkIdentity.Refused(journalBlocks());
            if (binding.identity().networkClass() == NetworkIdentity.NetworkClass.MAINNET) {
                throw new NetworkIdentity.Refused("the run panel does not sign on mainnet (ADR-005 M5)");
            }
            if (binding.identity().networkClass() == NetworkIdentity.NetworkClass.TESTNET && !testnetsAllowed()) {
                throw new NetworkIdentity.Refused(TESTNETS_OFF);
            }
            var entry = journal.journal().entries().stream().filter(e -> e.txHash().equals(txHash)).findFirst()
                    .orElseThrow(() -> new NetworkIdentity.Refused("no exported transaction " + txHash + " in this session's journal"));
            if (entry.handout() != com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.exported
                    || entry.state() != com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared) {
                throw new NetworkIdentity.Refused("that transaction is not an exported one still waiting for its signatures");
            }
            var tx = com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(entry.cbor());
            if (signed(tx)) return postImported(txHash, entry.reservation(), tx.bytes());   // M35A-FAB-41: a retry sends it again
            var body = com.bloxbean.intelliada.idea.joust.tx.TxCbor.body(tx);
            var node = new com.bloxbean.intelliada.idea.joust.host.chain.NodeChain(binding.api().copy(), binding.identity().networkId());
            var required = com.bloxbean.intelliada.idea.joust.sign.JoustSigner.requiredKeys(body, node::address);
            byte[] hash = com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(tx.body().of(tx.bytes()));
            var signing = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider();
            java.util.List<com.bloxbean.intelliada.idea.joust.tx.TxSplice.VkeyWitness> witnesses = new java.util.ArrayList<>();
            java.util.Set<String> covered = new java.util.LinkedHashSet<>();
            for (String text : witnessSets) {
                java.util.List<com.bloxbean.intelliada.idea.joust.tx.TxCbor.ImportedWitness> parsed;
            try {
                parsed = com.bloxbean.intelliada.idea.joust.tx.TxCbor.importedWitnesses(witnessBytes(text));
            } catch (com.bloxbean.intelliada.idea.joust.tx.TxCbor.Malformed m) {
                throw new NetworkIdentity.Refused("a witness file is not a witness set (" + m.getMessage() + ")");   // FAB-46
            }
            for (var w : parsed) {
                    String key = java.util.HexFormat.of().formatHex(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash224(w.vkey()));
                    if (!required.contains(key)) throw new NetworkIdentity.Refused("a witness is for key " + key + ", which the transaction does not require");
                    if (!signing.verify(w.signature(), hash, w.vkey())) throw new NetworkIdentity.Refused("the witness for key " + key + " does not verify");
                    if (covered.add(key)) witnesses.add(new com.bloxbean.intelliada.idea.joust.tx.TxSplice.VkeyWitness(w.vkey(), w.signature()));
                }
            }
            var accounts = com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance();
            java.util.List<com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.SigningKey> keys = new java.util.ArrayList<>();
            // Only accounts whose key the body requires and the import does not cover: no other key is read.
            java.util.List<String> needed = new java.util.ArrayList<>();
            // M35A-FAB-43 (L42): IntelliAda's own keys sign only a body this session exported, never one read back from disk.
            boolean ours = journal.settlement().exportedHere(entry.reservation());
            for (var a : ours ? signers() : java.util.List.<com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.Entry>of()) {
                String k = com.bloxbean.intelliada.idea.joust.sign.JoustSigner.paymentKey(a.address);
                if (signerIds.contains(a.id) && k != null && required.contains(k) && !covered.contains(k)) needed.add(a.id);
            }
            try {
                for (String id : needed) {
                    var k = accounts.signingKey(id, binding.identity().networkClass());
                    keys.add(k);
                    if (required.contains(k.fingerprint()) && covered.add(k.fingerprint())) {
                        byte[] sig = signing.signExtended(hash, k.privateKey());
                        if (!signing.verify(sig, hash, k.publicKey())) throw new NetworkIdentity.Refused("a signature did not verify");
                        witnesses.add(new com.bloxbean.intelliada.idea.joust.tx.TxSplice.VkeyWitness(k.publicKey(), sig));
                    }
                }
            } finally {
                for (var k : keys) java.util.Arrays.fill(k.privateKey(), (byte) 0);
            }
            java.util.Set<String> missing = new java.util.LinkedHashSet<>(required);
            missing.removeAll(covered);
            if (!missing.isEmpty()) {
                throw new NetworkIdentity.Refused("the transaction still needs a signature from " + String.join(", ", missing) + "; nothing was submitted"
                        + (ours ? "" : ". It was exported before this session, so IntelliAda adds none of its own; export it again to sign with IntelliAda's keys"));
            }
            byte[] signedBytes = com.bloxbean.intelliada.idea.joust.tx.TxSplice.splice(tx, witnesses);
            if (!com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(signedBytes).txHash().equals(txHash)) {
                throw new NetworkIdentity.Refused("the witnesses would change the transaction's id");
            }
            String signedHex = java.util.HexFormat.of().formatHex(signedBytes);
            journal.journal().update(entry.reservation(), e -> new com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry(e.reservation(),
                    e.txHash(), signedHex, e.validFrom(), e.validTo(), e.handout(), e.node(), e.state(), e.slot(), e.inclusion(), e.events(),
                    e.label()).withEvent("signed (imported)"));
            return postImported(txHash, entry.reservation(), signedBytes);
        }
    }

    private static boolean signed(com.bloxbean.intelliada.idea.joust.tx.TxCbor.Tx tx) throws Exception {
        return com.bloxbean.intelliada.idea.joust.tx.TxCbor.witnessEntries(tx).stream().anyMatch(w -> w.key() == 0);
    }

    /** Sends an imported, signed transaction (journaled first); an unknown outcome is sent again by the timer (FAB-41). */
    private Submitted postImported(String txHash, String reservation, byte[] signedBytes) throws Exception {
        String id = null;
        for (int attempt = 1; id == null; attempt++) {
            try {
                id = post(signedBytes);
            } catch (BlockfrostApi.NodeRefused refused) {
                throw new NetworkIdentity.Refused(refused.getMessage() + ". It was exported, so it may have been submitted "
                        + "elsewhere: it stays reserved until it lands or expires");
            } catch (BlockfrostApi.Failed unknown) {
                if (attempt >= SUBMIT_ATTEMPTS) {
                    throw new NetworkIdentity.Refused("the submission's outcome is unknown (" + unknown.getMessage()
                            + "); it is signed and journaled, and is sent again while it is valid (or import again to retry now)");
                }
                Thread.sleep(1_000L * attempt);
            }
        }
        if (!id.equals(txHash)) throw new NetworkIdentity.Refused("the node answered another transaction id (" + id + ")");
        return new Submitted(txHash, reservation, null, null);
    }

    /** Whether an exported transaction's witnesses were already imported (it is signed and only needs sending; FAB-41). */
    public boolean importedAlready(String txHash) throws Exception {
        if (journal == null) return false;
        for (var e : journal.journal().entries()) {
            if (e.txHash().equals(txHash)) return signed(com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(e.cbor()));
        }
        return false;
    }

    /** The exports of this session still unsigned and prepared: the ones {@link #forgetExport} may release (FAB-42). */
    public java.util.List<String> forgettableExports() throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (journal == null) return out;
        for (var e : journal.journal().entries()) {
            if (e.handout() == com.bloxbean.intelliada.idea.joust.journal.JournalStore.Handout.exported
                    && e.state() == com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared
                    && journal.settlement().exportedHere(e.reservation())
                    && !signed(com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(e.cbor()))) out.add(e.txHash());
        }
        return out;
    }

    /**
     * M35A-FAB-42 (E12): forgets an export of this session that was never signed here, releasing its inputs now instead
     * of at expiry. Devnets and testnets only. If someone still submits the file, a later call may conflict.
     */
    public void forgetExport(String txHash) throws Exception {
        synchronized (clock) {
            if (journal == null) throw new NetworkIdentity.Refused(journalBlocks());
            if (binding.identity().networkClass() == NetworkIdentity.NetworkClass.MAINNET) {
                throw new NetworkIdentity.Refused("an export on mainnet is held until chain evidence settles it (I30)");
            }
            if (!forgettableExports().contains(txHash)) {
                throw new NetworkIdentity.Refused("only an unsigned export of this session that is not on chain is forgotten");
            }
            var entry = journal.journal().entries().stream().filter(e -> e.txHash().equals(txHash)).findFirst().orElseThrow();
            journal.settlement().forgetExport(entry.reservation());
        }
    }

    /** A witness set as given: CBOR hex, or a TextEnvelope JSON whose {@code cborHex} is it (cardano-cli, wallets). */
    static byte[] witnessBytes(String text) throws NetworkIdentity.Refused {
        String t = text == null ? "" : text.strip();
        if (t.length() > 200_000) throw new NetworkIdentity.Refused("the witness set is too large");
        if (t.startsWith("{")) {
            try {
                JsonNode n = HostJson.parse(t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                t = n.path("cborHex").asText("");
            } catch (Exception e) {
                throw new NetworkIdentity.Refused("the witness file is neither CBOR hex nor a TextEnvelope");
            }
        }
        if (!t.matches("(?:[0-9a-fA-F]{2})+")) throw new NetworkIdentity.Refused("the witness set is not CBOR hex");
        return java.util.HexFormat.of().parseHex(t.toLowerCase(java.util.Locale.ROOT));
    }

    /** The exported transaction as a {@code cardano-cli} TextEnvelope (D14a). */
    public static String textEnvelope(Exported e) throws Exception {
        return HostJson.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(HostJson.object().put("type", "Tx ConwayEra")
                .put("description", "Unsigned (IntelliAda JOUST); needs " + String.join(", ", e.requiredKeys())).put("cborHex", e.unsignedCbor()));
    }

    /** Discards a body never handed out; null when it was discarded (or there was none), else why not. */
    private @Nullable String discardQuietly(@Nullable String reservation) {
        if (reservation == null || journal == null) return null;
        try {
            journal.discard(reservation);
            return null;
        } catch (Exception notDiscarded) {
            return notDiscarded.getMessage();
        }
    }

    /** Tests: this many of the next submission POSTs fail as if the node could not be reached (resends are not affected). */
    static final java.util.concurrent.atomic.AtomicInteger unreachableForTests = new java.util.concurrent.atomic.AtomicInteger();

    private String post(byte[] signed) throws BlockfrostApi.Failed, InterruptedException {
        if (unreachableForTests.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new BlockfrostApi.Failed("the node could not be reached to submit (simulated)");
        }
        return binding.api().submit(signed);
    }

    /** POST attempts before an unknown outcome is reported (#42); sending the same signed transaction again is harmless. */
    static final int SUBMIT_ATTEMPTS = 3;

    /**
     * #42: the settlement timer sends again a journaled submission still prepared and valid that the chain does not show
     * (it may never have reached the node). Outcomes are only logged; a 4xx here may mean the ledger already has it.
     */
    private void resend(com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry e) {
        try {
            var tx = com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(e.cbor());
            if (com.bloxbean.intelliada.idea.joust.tx.TxCbor.witnessEntries(tx).stream().noneMatch(w -> w.key() == 0)) return;   // unsigned
            binding.api().withTimeout(java.time.Duration.ofSeconds(3)).submit(tx.bytes());   // under the call lock: short (FAB-29)
            LOG.info("JOUST: sent " + e.label() + " again (" + e.txHash() + ")");
        } catch (InterruptedException i) {
            Thread.currentThread().interrupt();
        } catch (Exception other) {
            LOG.info("JOUST: sending " + e.label() + " again: " + other.getClass().getSimpleName());
        }
    }

    private static String label(String method, ObjectNode params) {
        if (method.equals("publish")) return "publish " + params.path("prerequisite").asText("");
        JsonNode c = params.path("call");
        return c.path("kind").asText("") + " " + c.path("method").asText("");
    }

    /**
     * Waits until {@code txHash}'s journal entry shows it on chain (included or final), running settlement passes; false
     * when it expired, or did not land within {@code timeout}. A failed chain read is retried (FAB-18); a stopped host or
     * a blocked journal refuses at once with its reason.
     */
    @org.jetbrains.annotations.ApiStatus.Internal
    public boolean awaitInclusion(String txHash, java.time.Duration timeout) throws Exception {
        if (journal == null) return false;
        long end = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < end) {
            String ended = running.session().ended();
            if (ended != null) throw new NetworkIdentity.Refused("the dev host stopped while waiting for the transaction: " + ended);
            String blocked = journal.buildingBlocked();
            if (blocked != null) throw new NetworkIdentity.Refused("waiting for the transaction stopped: " + blocked);
            synchronized (clock) {
                try {
                    journal.settlement().poll();
                } catch (InterruptedException i) {
                    throw i;
                } catch (Exception passFailed) {
                    // A failed read, a busy lock or a slow monitor passes by itself; a stop or a block is checked above (FAB-28).
                    LOG.info("JOUST: a settlement pass failed while waiting; retrying: " + passFailed.getClass().getSimpleName());
                }
            }
            for (var e : journal.journal().entries()) {
                if (!e.txHash().equals(txHash)) continue;
                switch (e.state()) {
                    case shallow, confirmed -> {
                        return true;
                    }
                    case expired, discarded -> {
                        return false;
                    }
                    default -> {
                    }
                }
            }
            // A public provider's quota (M35A-FAB-45): a testnet block is about every 20 s, so a pass every 5 s.
            Thread.sleep(binding.identity().networkClass() == NetworkIdentity.NetworkClass.TESTNET ? 5_000 : 1_000);
        }
        return false;
    }

    /**
     * D15's Deploy (M3.3b2): every outstanding prerequisite published and settled on chain before the next, then the
     * contract's {@code init} call. Returns what was submitted, in order (the last is {@code init}, with its instance).
     *
     * @param init the init call ({@code method} and {@code args}); its {@code contract}, {@code kind} and {@code address}
     *             are filled in
     */
    /** Deploy stopped; {@link #submitted()} is what it had submitted, in order (FAB-18). */
    public static final class DeployStopped extends Exception {
        private final java.util.List<Submitted> submitted;

        DeployStopped(String why, java.util.List<Submitted> submitted, @Nullable Throwable cause) {
            super(why, cause, false, false);
            this.submitted = java.util.List.copyOf(submitted);
        }

        public java.util.List<Submitted> submitted() {
            return submitted;
        }
    }

    /** Deploy's progress, for the panel: one line per step. */
    @FunctionalInterface
    public interface DeployProgress {
        void step(String what);
    }

    @org.jetbrains.annotations.ApiStatus.Internal
    public java.util.List<Submitted> deploy(String contract, String callerId, ObjectNode init, long ttlSlots, java.time.Duration settle)
            throws Exception {
        return deploy(contract, callerId, init, ttlSlots, settle, what -> { });
    }

    /** As {@link #deploy(String, String, ObjectNode, long, Duration)}, reporting each step. */
    @org.jetbrains.annotations.ApiStatus.Internal
    public java.util.List<Submitted> deploy(String contract, String callerId, ObjectNode init, long ttlSlots, java.time.Duration settle,
                                            DeployProgress progress) throws Exception {
        var accounts = com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance();
        String address = accounts.forSession(binding.identity()).stream().filter(e -> e.id.equals(callerId)).map(e -> e.address)
                .findFirst().orElseThrow(() -> new NetworkIdentity.Refused("the caller is not an account of this network"));
        java.util.List<Submitted> done = new java.util.ArrayList<>();
        java.util.Set<String> published = new java.util.HashSet<>();
        java.util.Set<String> evidenced = new java.util.HashSet<>();
        try {
            while (true) {
                JsonNode pre = prerequisites(contract);
                for (int again = 0; again < 10 && pre.isArray() && !pre.isEmpty() && published.contains(pre.get(0).path("id").textValue()); again++) {
                    Thread.sleep(1_000);   // the host's reads may trail the settlement pass by a moment (FAB-28)
                    pre = prerequisites(contract);
                }
                if (!pre.isArray() || pre.isEmpty()) break;
                String id = pre.get(0).path("id").textValue();
                if (!published.add(id)) {
                    throw new DeployStopped("the dev host still lists " + id + " as outstanding after it was published and landed; "
                            + "Deploy stopped before init", done, null);
                }
                progress.step("Publishing " + id);
                ObjectNode publish = HostJson.object().put("ttlSlots", ttlSlots).put("contract", contract).put("prerequisite", id).put("address", address);
                Submitted s;
                try {
                    s = submit("publish", publish, callerId, java.util.List.of());
                } catch (AlreadyRegistered known) {
                    // The host now holds the evidence; the same prerequisite is built again without the registration.
                    if (!evidenced.addAll(known.credentials())) throw known;   // told already: not a loop
                    published.remove(id);
                    progress.step("Registered already: " + String.join(", ", known.credentials()) + "; publishing again");
                    continue;
                }
                if (s == null) {
                    throw new DeployStopped("the dev host lists " + id + " as outstanding but has nothing to publish for it; Deploy stopped "
                            + "before init", done, null);
                }
                done.add(s);
                progress.step("Waiting for " + id + " to land (" + s.txHash() + ")");
                if (!awaitInclusion(s.txHash(), settle)) {
                    throw new DeployStopped("the publication of " + id + " did not land on chain in time; Deploy stopped", done, null);
                }
                registeredByInclusion(s.txHash());
            }
            progress.step("Creating the instance (init)");
            ObjectNode call = init.deepCopy().put("contract", contract).put("kind", "init").put("address", address);
            Submitted s = submit("prepare", HostJson.object().put("ttlSlots", ttlSlots).set("call", call), callerId, java.util.List.of());
            if (s != null) done.add(s);
            return done;
        } catch (DeployStopped stopped) {
            throw stopped;
        } catch (Exception failed) {
            throw new DeployStopped(failed.getMessage() == null ? failed.getClass().getSimpleName() : failed.getMessage(), done, failed);
        }
    }

    /** Every entry this session has seen, by reservation, oldest first (FAB-24: History outlives the journal's pruning). */
    private final java.util.LinkedHashMap<String, com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry> seen = new java.util.LinkedHashMap<>();

    /** How many entries History keeps. */
    static final int HISTORY = 500;

    /**
     * The session history (L7): every journal entry this session has seen, at its latest state, oldest first; final
     * entries the journal pruned (they hold no inputs) stay. Empty without a journal.
     */
    public java.util.List<com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry> history() throws Exception {
        if (journal == null) return java.util.List.of();
        var now = journal.journal().entries();
        synchronized (seen) {
            return mergeHistory(seen, now);
        }
    }

    /** Folds the journal's entries now into History (FAB-24, FAB-32); returns History, oldest first. */
    static java.util.List<com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry> mergeHistory(
            java.util.LinkedHashMap<String, com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry> seen,
            java.util.List<com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry> now) {
        {
            java.util.Set<String> present = new java.util.HashSet<>();
            for (var e : now) {
                present.add(e.reservation());
                seen.put(e.reservation(), withoutCbor(e));   // History needs no body (FAB-32)
            }
            // A body that left the journal while still prepared was released (refused, declined or discarded), not lost
            // to pruning, which only drops final ones (FAB-32).
            for (var k : new java.util.ArrayList<>(seen.keySet())) {
                var e = seen.get(k);
                if (!present.contains(k) && e.state() == com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared) {
                    seen.put(k, e.withState(com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.discarded, null).withEvent("released"));
                }
            }
            while (seen.size() > HISTORY) seen.remove(seen.keySet().iterator().next());
            return java.util.List.copyOf(seen.values());
        }
    }

    private static com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry withoutCbor(com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry e) {
        return new com.bloxbean.intelliada.idea.joust.journal.JournalStore.Entry(e.reservation(), e.txHash(), "", e.validFrom(), e.validTo(),
                e.handout(), e.node(), e.state(), e.slot(), e.inclusion(), e.events(), e.label());
    }

    // ---- recorded instances and the faucet (M3.4a) ---------------------------------------------------------------------

    /**
     * D15 (M3.5a): a publication that registers stake credentials has landed. Where the provider cannot report
     * registrations (DevKit's {@code /accounts} has no {@code registered} field), the host counts its own publication
     * only once it is final; Deploy goes on at inclusion, so the host is told each credential the landed body registers,
     * with its inclusion slot as evidence (the protocol's {@code registered}, {@code txHash} and {@code slot}).
     */
    private void registeredByInclusion(String txHash) throws Exception {
        if (journal == null) return;
        var entry = journal.journal().entries().stream().filter(e -> e.txHash().equals(txHash)).findFirst().orElse(null);
        if (entry == null || entry.inclusion() == null) return;
        var body = com.bloxbean.intelliada.idea.joust.tx.TxCbor.body(com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(entry.cbor()));
        for (String p : body.publishes()) {
            if (!p.startsWith("stakeRegistration:")) continue;
            ObjectNode reg = HostJson.object().put("credential", p.substring("stakeRegistration:".length()));
            reg.set("evidence", HostJson.object().put("txHash", txHash).put("slot", entry.inclusion().slot()));
            call("registered", reg, false);
        }
    }

    /** Tests: the recorded-instance store to use instead of the user's. */
    static volatile com.bloxbean.intelliada.idea.joust.journal.@Nullable InstanceStore instancesForTests;

    private static com.bloxbean.intelliada.idea.joust.journal.InstanceStore instances() {
        var t = instancesForTests;
        return t != null ? t : com.bloxbean.intelliada.idea.joust.journal.InstanceStore.forUser();
    }

    private void recordInstance(String contract, String instance, String txHash, String label) {
        try {
            instances().record(binding.identity().chainKey(), running.moduleDir(),
                    new com.bloxbean.intelliada.idea.joust.journal.InstanceStore.Recorded(contract, instance, txHash, label));
        } catch (Exception e) {
            LOG.info("JOUST: the instance could not be recorded: " + e.getClass().getSimpleName());   // convenience only
        }
    }

    /** The instances this module recorded for {@code contract} on this chain, oldest first (D15 "Persistence"). */
    public java.util.List<String> recorded(String contract) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (var r : instances().list(binding.identity().chainKey(), running.moduleDir())) if (r.contract().equals(contract)) out.add(r.instance());
        return out;
    }

    /**
     * Re-checks the recorded instances of {@code contract} against the chain (I17's re-check, M3.4a): one the host can
     * read is kept; one the host refuses to read (closed, or no longer on this chain) is forgotten, unless the
     * transaction that created it is still journaled as not yet on chain (FAB-35: an {@code init} in flight is not
     * readable yet); any other failure keeps it. Returns the instances kept.
     */
    public java.util.List<String> recheckRecorded(String contract) throws Exception {
        java.util.List<String> kept = new java.util.ArrayList<>();
        for (var r : instances().list(binding.identity().chainKey(), running.moduleDir())) {
            if (!r.contract().equals(contract)) continue;
            String instance = r.instance();
            try {
                view(contract, instance, null, null);
                kept.add(instance);
            } catch (HostError e) {
                if (e.kind().equals("refusal") && !inFlight(r.txHash())) {
                    instances().forget(binding.identity().chainKey(), running.moduleDir(), contract, instance);
                } else {
                    kept.add(instance);
                }
            }
        }
        return kept;
    }

    /** Whether {@code txHash} is journaled and not yet seen on chain (FAB-35); an unreadable journal counts as in flight. */
    private boolean inFlight(String txHash) {
        if (journal == null) return false;
        try {
            for (var e : journal.journal().entries()) {
                if (e.txHash().equals(txHash) && e.state() == com.bloxbean.intelliada.idea.joust.journal.JournalStore.State.prepared) return true;
            }
            return false;
        } catch (Exception unreadable) {
            return true;   // keep the record: forgetting is the step that loses something
        }
    }

    /**
     * DevKit's faucet (D15, L8): {@code ada} to {@code address}, in two outputs, so a fresh account has a seed input and
     * separate collateral for an {@code init}. Devnets only.
     */
    public void fund(String address, long ada) throws Exception {
        if (binding.identity().networkClass() != NetworkIdentity.NetworkClass.DEVNET) {
            throw new NetworkIdentity.Refused("the faucet is a devnet's");
        }
        if (ada < 2 || ada > 1_000_000) throw new IllegalArgumentException("fund between 2 and 1,000,000 ADA");
        if (!address.matches("addr_test1[0-9a-z]{20,200}")) throw new IllegalArgumentException("not a test address");
        checkBinding();   // FAB-38: the configuration as bound, not as edited since
        URI u = URI.create(String.valueOf(binding.bound().endpoint()));
        String admin = (faucetForTests != null ? faucetForTests : u.getScheme() + "://" + u.getHost() + ":10000") + "/local-cluster/api/addresses/topup";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        long[] parts = {ada / 2, ada - ada / 2};
        for (long part : parts) {
            String body = HostJson.MAPPER.writeValueAsString(HostJson.object().put("address", address).put("adaAmount", part));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(admin)).timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                throw new NetworkIdentity.Refused("DevKit's faucet answered HTTP " + r.statusCode() + ": "
                        + PlainText.literal(r.body().length() > 500 ? r.body().substring(0, 500) : r.body(), 500));
            }
        }
    }

    /** Tests: DevKit's admin base for the faucet. */
    static volatile @Nullable String faucetForTests;

    /** The contract's {@code x-joust}, as IntelliAda read it from the snapshot (I26), for the panel's forms. */
    public JsonNode callsOf(String contract) throws Exception {
        return anchors(contract).description().path("x-joust");
    }

    /** The accounts that may sign on this session's network (D13a). */
    public java.util.List<com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.Entry> signers() {
        return com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance().forSession(binding.identity());
    }

    public JsonNode prerequisites(String contract) throws Exception {
        checkDeployment(contract);   // D13: before any prerequisites, publish or prepare (M33A-CDX-1)
        return call("prerequisites", HostJson.object().put("contract", contract), true);
    }

    public JsonNode instances(String contract, int limit) throws Exception {
        return call("instances", HostJson.object().put("contract", contract).put("limit", limit), true);
    }

    /** The owned objects of an instance (M31B-CDX-4). */
    public JsonNode objects(String contract, String instance, int limit) throws Exception {
        return call("objects", HostJson.object().put("contract", contract).put("instance", instance).put("limit", limit), true);
    }

    /** A later page of an {@code instances} or {@code objects} listing (protocol: listing, after, limit; M31B-CDX-10). */
    public JsonNode nextPage(String method, String listing, long after, int limit) throws Exception {
        // Listings only (M33B1-SEC-15): a build never goes out through a page request, around build()'s checks.
        if (!method.equals("instances") && !method.equals("objects")) throw new IllegalArgumentException("not a listing: " + method);
        return call(method, HostJson.object().put("listing", listing).put("after", after).put("limit", limit), false);
    }

    /** Decodes a datum (hex CBOR) by the contract's declared schemas (M31B-CDX-4). */
    public JsonNode decode(String contract, String datumHex) throws Exception {
        return call("decode", HostJson.object().put("contract", contract).put("datum", datumHex), false);
    }

    /** The instance's decoded state ({@code view} null), or a named view with its arguments in the description's JSON encoding. */
    public JsonNode view(String contract, String instance, @Nullable String view, @Nullable ObjectNode args) throws Exception {
        ObjectNode p = HostJson.object().put("contract", contract).put("instance", instance);
        if (view == null) p.putNull("view");
        else p.put("view", view);
        p.set("args", args == null ? HostJson.object() : args);
        return call("view", p, true);
    }
}
