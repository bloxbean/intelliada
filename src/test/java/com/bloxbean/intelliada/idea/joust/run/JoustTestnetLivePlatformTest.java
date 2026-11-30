package com.bloxbean.intelliada.idea.joust.run;

import com.bloxbean.intelliada.idea.configuration.model.RemoteNode;
import com.bloxbean.intelliada.idea.core.util.NodeType;
import com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.JoustHostService;
import com.bloxbean.intelliada.idea.joust.host.chain.NetworkIdentity;
import com.bloxbean.intelliada.idea.joust.journal.JournalStore;
import com.bloxbean.intelliada.idea.joust.review.JoustReview;
import com.bloxbean.intelliada.idea.joust.settings.JoustToolsState;
import com.bloxbean.intelliada.idea.joust.tasks.JoustRunGuard;
import com.bloxbean.intelliada.idea.joust.verifier.JoustChecker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * ADR-005 M3.5's exit, live (L49): the Counter on a public testnet through the session's signing path, with the review
 * on (every signed transaction reviewed and accepted), and once through export and import. Opt-in by environment only,
 * never in CI: {@code JOUST_TESTNET} ({@code preprod} or {@code preview}), {@code JOUST_TESTNET_PROJECT_ID} (the
 * Blockfrost project id, never printed), {@code JOUST_TESTNET_ACCOUNT_FILE} (a 24-word phrase; created when absent, and
 * then the test stops and prints the address to fund) and {@code JOUST_FIXTURES} (with {@code counter-java} built).
 */
public class JoustTestnetLivePlatformTest extends BasePlatformTestCase {

    private static <T> T off(Callable<T> c) throws Exception {
        return PlatformTestUtil.waitForFuture(ApplicationManager.getApplication().executeOnPooledThread(c), 1_800_000);
    }

    private static ObjectNode call(String kind, String method, ObjectNode args) {
        ObjectNode c = HostJson.object().put("kind", kind).put("method", method);
        c.set("args", args);
        return c;
    }

    /** A {@code cardano-cli}-style key witness made outside the session, from the phrase alone. */
    private static String externalWitness(String unsignedCbor, String phrase, NodeType t) throws Exception {
        var tx = com.bloxbean.intelliada.idea.joust.tx.TxCbor.transaction(unsignedCbor);
        byte[] hash = com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(tx.body().of(tx.bytes()));
        var network = t == NodeType.BLOCKFROST_PREPROD ? com.bloxbean.cardano.client.common.model.Networks.preprod()
                : com.bloxbean.cardano.client.common.model.Networks.preview();
        var a = new com.bloxbean.cardano.client.account.Account(network, phrase);
        byte[] pub = a.publicKeyBytes(), priv = a.privateKeyBytes();
        byte[] sig = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider().signExtended(hash, priv);
        var h = HexFormat.of();
        return "{\"type\":\"TxWitness ConwayEra\",\"cborHex\":\"a10081825820" + h.formatHex(pub) + "5840" + h.formatHex(sig) + "\"}";
    }

    /**
     * A faucet pays one UTxO, and an {@code init} needs a seed input and separate collateral (as DevKit's faucet pays two
     * outputs for): with fewer than four UTxOs, the account pays itself four outputs of 100 ADA first (test setup only,
     * signed by CCL outside the session), and the test waits until they are on chain.
     */
    private static void splitIfNeeded(NodeType t, String projectId, String phrase) throws Exception {
        var network = t == NodeType.BLOCKFROST_PREPROD ? com.bloxbean.cardano.client.common.model.Networks.preprod()
                : com.bloxbean.cardano.client.common.model.Networks.preview();
        String url = "https://cardano-" + (t == NodeType.BLOCKFROST_PREPROD ? "preprod" : "preview") + ".blockfrost.io/api/v0/";
        var backend = new com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService(url, projectId);
        var a = new com.bloxbean.cardano.client.account.Account(network, phrase);
        var utxos = backend.getUtxoService().getUtxos(a.baseAddress(), 100, 1);
        int have = utxos.isSuccessful() && utxos.getValue() != null ? utxos.getValue().size() : 0;
        if (have >= 4) return;
        var tx = new com.bloxbean.cardano.client.quicktx.Tx().from(a.baseAddress());
        for (int i = 0; i < 4; i++) tx.payToAddress(a.baseAddress(), com.bloxbean.cardano.client.api.model.Amount.ada(100));
        var r = new com.bloxbean.cardano.client.quicktx.QuickTxBuilder(backend).compose(tx)
                .mergeOutputs(false)   // four separate outputs, not one
                .withSigner(com.bloxbean.cardano.client.function.helper.SignerProviders.signerFrom(a)).complete();
        assertTrue("the split was submitted: " + r, r.isSuccessful());
        System.out.println("JOUST-LIVE split " + r.getValue());
        for (int i = 0; i < 60; i++) {
            Thread.sleep(5_000);
            var now = backend.getUtxoService().getUtxos(a.baseAddress(), 100, 1);
            if (now.isSuccessful() && now.getValue() != null && now.getValue().size() >= 4) return;
        }
        fail("the split did not land within five minutes");
    }

    /** The Counter's {@code count} field, wherever the view nests it (FAB-45: not a substring of the whole answer). */
    private static String count(JsonNode state) {
        JsonNode c = state.findValue("count");
        assertNotNull("the view has a count: " + state, c);
        return c.asText();
    }

    public void testTheCounterOnAPublicTestnetWithTheReviewAndOnceThroughExportAndImport() throws Exception {
        String net = System.getenv("JOUST_TESTNET"), projectId = System.getenv("JOUST_TESTNET_PROJECT_ID"),
                accountFile = System.getenv("JOUST_TESTNET_ACCOUNT_FILE"), fixtures = System.getenv("JOUST_FIXTURES");
        String bundle = System.getProperty("joust.verifier.dir", ""), java = System.getProperty("joust.lint.java", "");
        if (net == null || projectId == null || accountFile == null || fixtures == null || bundle.isEmpty() || java.isEmpty()) {
            System.out.println("JOUST-SKIPPED " + getName() + ": the live testnet run is opt-in");
            return;
        }
        NodeType type = switch (net) {
            case "preprod" -> NodeType.BLOCKFROST_PREPROD;
            case "preview" -> NodeType.BLOCKFROST_PREVIEW;
            default -> throw new AssertionError("JOUST_TESTNET is preprod or preview");
        };
        Path phraseFile = Path.of(accountFile);
        if (!Files.isRegularFile(phraseFile)) {
            var c = JoustAccounts.getInstance().createFreshForBackup("live-" + net, NetworkIdentity.NetworkClass.TESTNET);
            if (phraseFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {   // created private (FAB-45)
                Files.createFile(phraseFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            Files.writeString(phraseFile, c.phrase(), StandardCharsets.UTF_8);
            JoustAccounts.getInstance().remove(c.entry().id);
            System.out.println("JOUST-FUND " + net + " " + c.entry().address);
            return;
        }
        String phrase = Files.readString(phraseFile, StandardCharsets.UTF_8).trim();
        splitIfNeeded(type, projectId, phrase);

        var st = JoustToolsState.getInstance().getState();
        boolean wasAllowed = st.allowPublicTestnets, wasConfirm = st.confirmTestnetTransactions;
        RemoteNode node = new RemoteNode();
        node.setId("live-" + net);
        node.setName("Live " + net);
        node.setNodeType(type);
        node.setApiEndpoint("https://cardano-" + net + ".blockfrost.io/api/v0");
        node.setAuthKey(projectId);
        node.setProtocolMagic(type == NodeType.BLOCKFROST_PREPROD ? "1" : "2");
        Path module = Path.of(fixtures, "counter-java");
        assertTrue("fixture " + module + " is built (joustHostSpec)", Files.isRegularFile(module.resolve("build/joust/host-spec.json")));
        JoustAccounts.Entry account = null;
        try {
            st.allowPublicTestnets = true;
            st.confirmTestnetTransactions = true;
            com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance().addRemoteNode(node);
            account = JoustAccounts.getInstance().importMnemonic("live-" + net, NetworkIdentity.NetworkClass.TESTNET, phrase);
            String id = account.id, address = account.address;
            System.out.println("JOUST-LIVE " + net + " account " + address);

            JoustRunSession.checkerForTests = JoustChecker.forTests(Path.of(bundle), Path.of(java));
            TrustedProjects.setProjectTrusted(getProject(), true);
            JoustHostService.confirmForTests = (project, d, spec, version) -> true;
            JoustHostService service = JoustHostService.getInstance(getProject());
            JoustRunGuard guard = JoustRunGuard.capture(getProject());
            JournalStore journal = new JournalStore(Files.createTempDirectory("joust-live-journal"));
            JoustRunSession.Launcher launcher = (init, key, reads) -> service.launch(guard, module, init, key, reads, e -> { });
            var binding = JoustRunSession.bind(node);
            assertEquals(NetworkIdentity.NetworkClass.TESTNET, binding.identity().networkClass());
            JoustRunSession s = off(() -> JoustRunSession.start(service, module, binding, journal, launcher, r -> { }));
            try {
                // The review, as the panel installs it for testnets: every signed transaction is shown and accepted here.
                List<JoustReview.Summary> reviewed = new ArrayList<>();
                s.reviewer(summary -> {
                    synchronized (reviewed) {
                        reviewed.add(summary);
                    }
                    System.out.println("JOUST-LIVE reviewed: " + summary);
                    return true;
                });
                String contract = s.running().initialize().path("contracts").get(0).path("name").textValue();
                ObjectNode init = HostJson.object().put("method", "init");
                init.set("args", HostJson.object());
                List<JoustRunSession.Submitted> deployed = off(() -> s.deploy(contract, id, init, JoustRunPanel.ttl(s), Duration.ofMinutes(15)));
                JoustRunSession.Submitted made = deployed.get(deployed.size() - 1);
                assertTrue("init lands", off(() -> s.awaitInclusion(made.txHash(), Duration.ofMinutes(10))));
                System.out.println("JOUST-LIVE deployed " + deployed.size() + " tx(s); instance " + made.instance() + " init " + made.txHash());
                int afterDeploy = reviewed.size();
                assertTrue("each deploy transaction was reviewed", afterDeploy >= deployed.size());

                ObjectNode inc = call("action", "increment", HostJson.object().put("by", "3")).put("instance", made.instance());
                inc.put("contract", contract).put("address", address);
                var incremented = off(() -> s.submit("prepare", HostJson.object().put("ttlSlots", JoustRunPanel.ttl(s)).set("call", inc), id, List.of()));
                assertTrue("increment lands", off(() -> s.awaitInclusion(incremented.txHash(), Duration.ofMinutes(10))));
                System.out.println("JOUST-LIVE increment " + incremented.txHash());
                assertEquals("the increment was reviewed", afterDeploy + 1, reviewed.size());
                assertFalse("the review read the transaction", reviewed.get(afterDeploy).reduced());
                JsonNode state = off(() -> s.view(contract, made.instance(), null, null));
                assertEquals("the count after +3: " + state, "3", count(state));

                // Once through export and import: signed outside the session from the phrase, then imported.
                ObjectNode inc2 = call("action", "increment", HostJson.object().put("by", "4")).put("instance", made.instance());
                inc2.put("contract", contract).put("address", address);
                var exported = off(() -> s.exportUnsigned(HostJson.object().put("ttlSlots", JoustRunPanel.exportTtl(s)).set("call", inc2), id, List.of()));
                assertTrue(JoustRunSession.textEnvelope(exported).contains("\"Tx ConwayEra\""));
                assertEquals("the export was reviewed", afterDeploy + 2, reviewed.size());
                String witness = externalWitness(exported.unsignedCbor(), phrase, type);
                var imported = off(() -> s.importWitnesses(exported.txHash(), List.of(witness), List.of()));
                assertTrue("the imported call lands", off(() -> s.awaitInclusion(imported.txHash(), Duration.ofMinutes(10))));
                System.out.println("JOUST-LIVE exported and imported " + imported.txHash());
                state = off(() -> s.view(contract, made.instance(), null, null));
                assertEquals("the count after +4: " + state, "7", count(state));

                ObjectNode close = call("destroy", "close", HostJson.object()).put("instance", made.instance());
                close.put("contract", contract).put("address", address);
                var closed = off(() -> s.submit("prepare", HostJson.object().put("ttlSlots", JoustRunPanel.ttl(s)).set("call", close), id, List.of()));
                assertTrue("close lands", off(() -> s.awaitInclusion(closed.txHash(), Duration.ofMinutes(10))));
                System.out.println("JOUST-LIVE close " + closed.txHash() + "; reviewed " + reviewed.size() + " transaction(s)");
            } finally {
                service.stop(module);
            }
        } finally {
            JoustRunSession.checkerForTests = null;
            com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance().removeRemoteNode(node);
            if (account != null) JoustAccounts.getInstance().remove(account.id);
            st.allowPublicTestnets = wasAllowed;
            st.confirmTestnetTransactions = wasConfirm;
        }
    }
}
