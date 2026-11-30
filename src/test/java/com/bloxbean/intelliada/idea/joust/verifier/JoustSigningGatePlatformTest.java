package com.bloxbean.intelliada.idea.joust.verifier;

import com.bloxbean.intelliada.idea.joust.JoustTestTools;
import com.bloxbean.intelliada.idea.joust.host.HostJson;
import com.bloxbean.intelliada.idea.joust.host.HostSnapshot;
import com.bloxbean.intelliada.idea.joust.host.HostSpec;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** M33A-DES-3: the composed gate on the real fixture launch set (tool-gated on JOUST_HOST_FIXTURE). */
public class JoustSigningGatePlatformTest extends BasePlatformTestCase {

    public void testTheFixtureMaySignAndAShadowedVerifierMayNot() throws Exception {
        String fixture = JoustTestTools.env("JOUST_HOST_FIXTURE", "testTheFixtureMaySign");
        if (fixture == null) return;
        HostSpec spec = HostSpec.read(Path.of(fixture));
        HostSnapshot s = HostSnapshot.create(spec, Files.createTempDirectory("gate"));
        try {
            ObjectNode init = HostJson.object();
            init.putObject("versions").putObject("engine").put("joust", "0.1.0-pre3-01bad1f-SNAPSHOT");
            var gate = JoustSigningGate.evaluate(JoustVersionPolicy.reviewed(), spec, s, init, 0, 25);
            assertTrue(gate.why(), gate.maySign());
            assertEquals("5de2e73fb4674a846230cb548335f0e095c3997043fcedfc7fc9c4ed", gate.anchors().get("org.example.counter.Counter").contract().hash());
            assertEquals("every described contract, not a caller's subset", java.util.Set.of("org.example.counter.Counter"), gate.anchors().keySet());
            // L51: the npm set's verifiers are this reviewed julc-state-verifier jar's scripts.
            for (var n : NpmBuildAnchors.reviewed()) {
                if (!n.checkedAgainst().equals("0.1.0-pre3-01bad1f-SNAPSHOT")) continue;
                for (String v : List.of("OutputVerifier", "MapVerifier")) {
                    var copies = s.anchorsNamed("META-INF/plutus/" + v + ".plutus.json");
                    assertEquals(v, 1, copies.size());
                    String cbor = HostJson.parseResource(copies.get(0).bytes()).path("cborHex").textValue();
                    assertEquals(v + " of npm set " + n.label(), JoustAnchors.scriptHash(java.util.HexFormat.of().parseHex(cbor)),
                            n.verifiers().get(v));
                }
            }
            ObjectNode other = HostJson.object();
            other.putObject("versions").putObject("engine").put("joust", "0.1.0-other");
            assertFalse(JoustSigningGate.evaluate(JoustVersionPolicy.reviewed(), spec, s, other, 0, 25).maySign());
        } finally {
            s.delete();
        }
    }
}
