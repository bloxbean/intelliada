package com.bloxbean.intelliada.idea.joust.run;

import com.bloxbean.intelliada.idea.configuration.model.RemoteNode;
import com.bloxbean.intelliada.idea.core.util.NodeType;
import com.bloxbean.intelliada.idea.joust.JoustTestTools;
import com.bloxbean.intelliada.idea.joust.core.JoustToolValidator;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.JoustHostService;
import com.bloxbean.intelliada.idea.joust.journal.JournalStore;
import com.bloxbean.intelliada.idea.joust.settings.JoustToolsState;
import com.bloxbean.intelliada.idea.joust.tasks.JoustRunGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intellij.ide.trustedProjects.TrustedProjects;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * ADR-005 M3b's exit (tool-gated, DevKit): an npm project made by {@code npm create joust -- --template node} (the
 * Counter in {@code .jsc}), installed and built ({@code JOUST_NPM_FIXTURE}), run through its own npm dev host: the
 * fingerprint IntelliAda computed is the host's, the reviewed npm set lets it sign, and the Counter is deployed,
 * incremented, read (state only: npm serves no named views) and closed.
 */
public class JoustNpmDevKitPlatformTest extends BasePlatformTestCase {

    private JoustToolsState.Data saved;

    private static <T> T off(Callable<T> c) throws Exception {
        return com.intellij.testFramework.PlatformTestUtil.waitForFuture(
                com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(c), 600_000);
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            if (saved != null) JoustToolsState.getInstance().loadState(saved);
            JoustHostService.confirmForTests = null;
            JoustRunSession.checkerForTests = null;
        } finally {
            super.tearDown();
        }
    }

    private static ObjectNode call(String kind, String method, ObjectNode args) {
        ObjectNode c = HostJson.object().put("kind", kind).put("method", method);
        c.set("args", args);
        return c;
    }

    public void testAnNpmCounterIsDeployedCalledAndClosed() throws Exception {
        String fixture = JoustTestTools.env("JOUST_NPM_FIXTURE", getName());
        String store = JoustTestTools.env("JOUST_DEVKIT_STORE", getName());
        String nodeExe = JoustTestTools.env("JOUST_NODE", getName());
        if (fixture == null || store == null || nodeExe == null) return;
        String bundle = System.getProperty("joust.verifier.dir", ""), java = System.getProperty("joust.lint.java", "");
        if (bundle.isEmpty() || java.isEmpty() || !Files.isDirectory(Path.of(bundle, "lib"))) {
            if (JoustTestTools.required()) throw new AssertionError("this test needs the bundled checker and a JDK 25");
            System.out.println("JOUST-SKIPPED " + getName() + ": no bundled checker or JDK 25");
            return;
        }
        JoustToolsState state = JoustToolsState.getInstance();
        saved = state.getState();
        JoustToolsState.Data d = new JoustToolsState.Data();
        d.nodePath = nodeExe;
        state.loadState(d);
        state.setValidatedNode(JoustToolValidator.identityOf(Path.of(nodeExe).toRealPath()), "test");

        JoustRunSession.checkerForTests = com.bloxbean.intelliada.idea.joust.verifier.JoustChecker.forTests(Path.of(bundle), Path.of(java));
        TrustedProjects.setProjectTrusted(getProject(), true);
        JoustHostService.confirmForTests = (project, dir, spec, version) -> spec == null;   // the npm host: no Gradle spec
        RemoteNode node = new RemoteNode();
        node.setId("devkit-npm-test");
        node.setName("DevKit");
        node.setNodeType(NodeType.LocalYaciDevKit);
        node.setApiEndpoint(store);
        node.setProtocolMagic("42");
        var nodes = com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance();
        Path module = Path.of(fixture);
        assertTrue("an npm module", JoustHostService.isNpm(module));
        JournalStore journalStore = new JournalStore(Files.createTempDirectory("joust-npm-journal"));
        JoustHostService service = JoustHostService.getInstance(getProject());
        JoustRunGuard guard = JoustRunGuard.capture(getProject());
        var account = JoustSignDevKitPlatformTest.fresh("npm");
        String caller = account.id, address = account.address;
        try {
            nodes.addRemoteNode(node);
            JoustRunSession.Launcher launcher = (init, key, reads) -> service.launch(guard, module, init, key, reads, e -> { });
            JoustRunSession s = off(() -> JoustRunSession.start(service, module, JoustRunSession.bind(node), journalStore, launcher, r -> { }));
            assertNotNull("an npm host", s.running().npm());
            assertEquals("the host's fingerprint is IntelliAda's", s.running().npm().digest(), s.running().initialize().path("fingerprint").textValue());
            assertNull("the reviewed npm set lets it sign: " + s.signingDisabled(), s.signingDisabled());
            assertEquals(List.of("app.Counter"), JoustRunPanel.builtContracts(module));
            String contract = s.running().initialize().path("contracts").get(0).path("name").textValue();
            assertEquals("app.Counter", contract);

            ObjectNode init = HostJson.object().put("method", "init");
            init.set("args", HostJson.object());
            List<JoustRunSession.Submitted> deployed = off(() -> s.deploy(contract, caller, init, 300, Duration.ofMinutes(3)));
            JoustRunSession.Submitted made = deployed.get(deployed.size() - 1);
            assertNotNull("init creates an instance", made.instance());
            assertTrue("init lands", off(() -> s.awaitInclusion(made.txHash(), Duration.ofMinutes(3))));

            ObjectNode inc = call("action", "increment", HostJson.object().put("by", "3")).put("instance", made.instance());
            inc.put("contract", contract).put("address", address);
            var incremented = off(() -> s.submit("prepare", HostJson.object().put("ttlSlots", 300).set("call", inc), caller, List.of()));
            assertTrue("increment lands", off(() -> s.awaitInclusion(incremented.txHash(), Duration.ofMinutes(3))));
            JsonNode st = off(() -> s.view(contract, made.instance(), null, null));
            JsonNode count = st.findValue("count");
            assertNotNull("the state has a count: " + st, count);
            assertEquals("the count after +3: " + st, "3", count.isTextual() ? count.textValue() : count.asText());

            ObjectNode close = call("destroy", "close", HostJson.object()).put("instance", made.instance());
            close.put("contract", contract).put("address", address);
            var closed = off(() -> s.submit("prepare", HostJson.object().put("ttlSlots", 300).set("call", close), caller, List.of()));
            assertTrue("close lands", off(() -> s.awaitInclusion(closed.txHash(), Duration.ofMinutes(3))));
            System.out.println("JOUST-NPM deployed " + deployed.size() + " tx(s), increment " + incremented.txHash() + ", close " + closed.txHash());
        } finally {
            nodes.removeRemoteNode(node);
            service.stop(module);
            com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance().remove(account.id);
        }
    }

    /**
     * M3B-FAB-48 (the maintainer's choice): an npm JOUST no reviewed set matches (here one host file patched in a copy of
     * the fixture) signs on a devnet only through the review: the session warns, refuses without a reviewer, and with
     * one every transaction is reviewed and lands.
     */
    public void testAnUnreviewedNpmJoustSignsOnADevnetOnlyThroughTheReview() throws Exception {
        String fixture = JoustTestTools.env("JOUST_NPM_FIXTURE", getName());
        String store = JoustTestTools.env("JOUST_DEVKIT_STORE", getName());
        String nodeExe = JoustTestTools.env("JOUST_NODE", getName());
        if (fixture == null || store == null || nodeExe == null) return;
        String bundle = System.getProperty("joust.verifier.dir", ""), java = System.getProperty("joust.lint.java", "");
        if (bundle.isEmpty() || java.isEmpty() || !Files.isDirectory(Path.of(bundle, "lib"))) {
            if (JoustTestTools.required()) throw new AssertionError("this test needs the bundled checker and a JDK 25");
            return;
        }
        Path module = Files.createTempDirectory("joust-npm-unreviewed").resolve("app");
        Process cp = new ProcessBuilder("cp", "-R", Path.of(fixture).toString(), module.toString()).inheritIO().start();
        assertEquals(0, cp.waitFor());
        Path frames = module.resolve("node_modules/@julclang/joust/src/host/frames.js");
        Files.writeString(frames, Files.readString(frames) + "\n// patched by IntelliAda's test: not a reviewed file\n");

        JoustToolsState state = JoustToolsState.getInstance();
        saved = state.getState();
        JoustToolsState.Data d = new JoustToolsState.Data();
        d.nodePath = nodeExe;
        state.loadState(d);
        state.setValidatedNode(JoustToolValidator.identityOf(Path.of(nodeExe).toRealPath()), "test");
        JoustRunSession.checkerForTests = com.bloxbean.intelliada.idea.joust.verifier.JoustChecker.forTests(Path.of(bundle), Path.of(java));
        TrustedProjects.setProjectTrusted(getProject(), true);
        JoustHostService.confirmForTests = (project, dir, spec, version) -> spec == null;
        RemoteNode node = new RemoteNode();
        node.setId("devkit-npm-unreviewed");
        node.setName("DevKit");
        node.setNodeType(NodeType.LocalYaciDevKit);
        node.setApiEndpoint(store);
        node.setProtocolMagic("42");
        var nodes = com.bloxbean.intelliada.idea.configuration.service.RemoteNodeState.getInstance();
        JoustHostService service = JoustHostService.getInstance(getProject());
        JoustRunGuard guard = JoustRunGuard.capture(getProject());
        var account = JoustSignDevKitPlatformTest.fresh("npm-unreviewed");
        try {
            nodes.addRemoteNode(node);
            JoustRunSession.Launcher launcher = (init, key, reads) -> service.launch(guard, module, init, key, reads, e -> { });
            JournalStore journalStore = new JournalStore(Files.createTempDirectory("joust-npm-unreviewed-journal"));
            JoustRunSession s = off(() -> JoustRunSession.start(service, module, JoustRunSession.bind(node), journalStore, launcher, r -> { }));
            assertNull("a devnet still signs: " + s.signingDisabled(), s.signingDisabled());
            assertNotNull("but warns", s.unreviewedJoust());
            assertTrue(s.unreviewedJoust(), s.unreviewedJoust().contains("frames.js"));
            String contract = "app.Counter";
            ObjectNode init = HostJson.object().put("method", "init");
            init.set("args", HostJson.object());
            try {
                off(() -> s.deploy(contract, account.id, init.deepCopy(), 300, Duration.ofMinutes(3)));
                fail("an unreviewed JOUST signed without the review");
            } catch (Throwable expected) {
                assertTrue(String.valueOf(expected.getMessage()), String.valueOf(expected.getMessage()).contains("review"));
            }
            java.util.concurrent.atomic.AtomicInteger reviewed = new java.util.concurrent.atomic.AtomicInteger();
            s.reviewer(new JoustRunSession.Reviewer() {
                @Override
                public boolean approve(com.bloxbean.intelliada.idea.joust.review.JoustReview.Summary summary) {
                    return true;   // the settings' "no review on devnets": an unreviewed JOUST must not take this path
                }

                @Override
                public boolean approveUnreviewed(com.bloxbean.intelliada.idea.joust.review.JoustReview.Summary summary) {
                    reviewed.incrementAndGet();
                    return true;
                }
            });
            List<JoustRunSession.Submitted> deployed = off(() -> s.deploy(contract, account.id, init, 300, Duration.ofMinutes(3)));
            JoustRunSession.Submitted made = deployed.get(deployed.size() - 1);
            assertTrue("init lands", off(() -> s.awaitInclusion(made.txHash(), Duration.ofMinutes(3))));
            assertEquals("every transaction was reviewed", deployed.size(), reviewed.get());
        } finally {
            nodes.removeRemoteNode(node);
            service.stop(module);
            com.bloxbean.intelliada.idea.joust.accounts.JoustAccounts.getInstance().remove(account.id);
        }
    }
}
