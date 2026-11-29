package com.bloxbean.intelliada.idea.joust.run;

import com.bloxbean.intelliada.idea.configuration.model.RemoteNode;
import com.bloxbean.intelliada.idea.core.util.NodeType;
import com.bloxbean.intelliada.idea.joust.host.chain.NetworkIdentity;
import com.bloxbean.intelliada.idea.joust.settings.JoustToolsState;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.util.List;

/** ADR-005 D14, D14a (M3.5): with public testnets on, a testnet binding still refuses before any call what is not preprod's or preview's. */
public class JoustTestnetBindPlatformTest extends BasePlatformTestCase {

    private static RemoteNode node(NodeType t, String endpoint, String key, String magic) {
        RemoteNode n = new RemoteNode();
        n.setId("t-" + t);
        n.setNodeType(t);
        n.setApiEndpoint(endpoint);
        n.setAuthKey(key);
        n.setProtocolMagic(magic);
        return n;
    }

    private static void refused(RemoteNode n, String why) throws Exception {
        try {
            JoustRunSession.bind(n, null, () -> List.of(n));
            fail("bound " + n.getNodeType() + " " + n.getApiEndpoint());
        } catch (NetworkIdentity.Refused expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(why));
        }
    }

    public void testATestnetBindingRefusesWhatIsNotPreprodOrPreviewOverHttps() throws Exception {
        var st = JoustToolsState.getInstance().getState();
        boolean was = st.allowPublicTestnets;
        try {
            st.allowPublicTestnets = false;
            refused(node(NodeType.BLOCKFROST_PREVIEW, "https://cardano-preview.blockfrost.io/api/v0", "previewX", null), "public testnets are off");
            st.allowPublicTestnets = true;
            refused(node(NodeType.BLOCKFROST_PREPROD, "http://cardano-preprod.blockfrost.io/api/v0", "preprodX", null), "HTTPS");
            refused(node(NodeType.BLOCKFROST_PREPROD, "https://cardano-preprod.blockfrost.io/api/v0", "", null), "no project id");
            refused(node(NodeType.BLOCKFROST_PREPROD, "https://cardano-preprod.blockfrost.io/api/v0", "preprodX", "2"), "preprod's (1)");
            refused(node(NodeType.BLOCKFROST_MAINNET, "https://cardano-mainnet.blockfrost.io/api/v0", "mainnetX", null), "preprod and preview");
        } finally {
            st.allowPublicTestnets = was;
        }
    }
}
