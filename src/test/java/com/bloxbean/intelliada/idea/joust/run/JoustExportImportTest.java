package com.bloxbean.intelliada.idea.joust.run;

import com.bloxbean.intelliada.idea.configuration.model.RemoteNode;
import com.bloxbean.intelliada.idea.core.util.NodeType;
import com.bloxbean.intelliada.idea.joust.host.chain.NetworkIdentity;
import com.bloxbean.intelliada.idea.joust.tx.TxCbor;
import org.junit.Test;

import java.util.HexFormat;
import java.util.List;

import static org.junit.Assert.*;

/** ADR-005 D14a (M3.5): the witness forms import accepts and refuses, and the testnet binding's refusals. */
public class JoustExportImportTest {

    private static final String VK = "11".repeat(32), SIG = "22".repeat(64);
    private static final String PAIR = "82" + "5820" + VK + "5840" + SIG;

    private static List<TxCbor.ImportedWitness> parse(String hex) throws Exception {
        return TxCbor.importedWitnesses(HexFormat.of().parseHex(hex));
    }

    @Test
    public void everyAcceptedFormGivesItsVkeyWitnesses() throws Exception {
        assertEquals("a CIP-30 witness set", 1, parse("a1" + "00" + "81" + PAIR).size());
        assertEquals("the set tagged 258", 2, parse("a1" + "00" + "d90102" + "82" + PAIR + PAIR).size());
        assertEquals("cardano-cli's key witness", 1, parse("82" + "00" + PAIR).size());
        var w = parse("82" + "00" + PAIR).get(0);
        assertEquals(VK, HexFormat.of().formatHex(w.vkey()));
        assertEquals(SIG, HexFormat.of().formatHex(w.signature()));
        // A whole signed transaction: only its vkey witnesses (key 0) are taken, the rest skipped.
        String body = "a2" + "00" + "81" + "825820" + "33".repeat(32) + "00" + "03" + "1903e8";
        assertEquals(1, parse("84" + body + "a2" + "00" + "81" + PAIR + "05" + "80" + "f5" + "f6").size());
        assertArrayEquals("a TextEnvelope's cborHex", HexFormat.of().parseHex("8200" + PAIR),
                JoustRunSession.witnessBytes("{\"type\":\"TxWitness ConwayEra\",\"description\":\"\",\"cborHex\":\"8200" + PAIR + "\"}"));
    }

    @Test
    public void anythingButVkeyWitnessesIsRefused() {
        for (String bad : List.of(
                "a2" + "00" + "81" + PAIR + "05" + "80",          // a witness set with redeemers too
                "82" + "01" + PAIR,                               // a bootstrap key witness
                "a1" + "00" + "81" + "82" + "5820" + VK + "5820" + "22".repeat(32),   // a 32-byte signature
                "a1" + "00" + "81" + PAIR + "00",                 // bytes after the item
                "a1" + "00" + "80",                               // no witness at all
                "01")) {
            try {
                parse(bad);
                fail("accepted " + bad);
            } catch (TxCbor.Malformed expected) {
                // refused
            } catch (Exception other) {
                fail(other.toString());
            }
        }
        try {
            JoustRunSession.witnessBytes("not hex");
            fail("accepted text");
        } catch (NetworkIdentity.Refused expected) {
            // refused
        }
    }

    @Test
    public void aTestnetIsRefusedBeforeAnyNetworkCallUnlessItIsOnHttpsWithAProjectId() throws Exception {
        RemoteNode n = new RemoteNode();
        n.setId("preprod");
        n.setNodeType(NodeType.BLOCKFROST_PREPROD);
        n.setApiEndpoint("http://cardano-preprod.blockfrost.io/api/v0");
        n.setAuthKey("preprodXYZ");
        // The opt-in is off without an application: the first refusal.
        try {
            JoustRunSession.bind(n, null, () -> List.of(n));
            fail("bound without the opt-in");
        } catch (NetworkIdentity.Refused expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("public testnets are off"));
        }
    }
}
