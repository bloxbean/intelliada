package com.bloxbean.intelliada.idea.joust.verifier;

import com.bloxbean.intelliada.idea.joust.host.HostSnapshot;
import com.bloxbean.intelliada.idea.joust.host.HostSpec;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * What a running host's build gives IntelliAda's own checks (ADR-005 D12, D13), whichever ecosystem built it: the
 * contracts it describes (the host's discovery rule), each one's description and recomputed script hash, its anchors for
 * a network, and the signing gate (the version policy over the whole build). Gradle reads the verified class-path
 * snapshot; npm (M3b) reads the {@code contracts.json} bytes IntelliAda fingerprinted and an npm reviewed set.
 */
public interface BuildAnchors {

    /** The contracts the build describes, in the host's discovery order. */
    List<String> describedContracts() throws JoustAnchors.Refused;

    /** The contract's description as the host reads it first (its status: parameterized or not). */
    JsonNode description(String contract) throws JoustAnchors.Refused;

    /** A contract's own description and recomputed script hash, without its verifiers (M33A-CDX-28). */
    JoustAnchors.ContractScript contractScript(String contract) throws JoustAnchors.Refused;

    /** The contract's anchors for network id 0 or 1: never taken from the host. */
    JoustAnchors.Anchors derive(String contract, int networkId) throws JoustAnchors.Refused;

    /** Whether the build may sign at all (L31; M33A-DES-13), over every contract it describes. */
    JoustSigningGate.Gate gate(JsonNode initialize, int networkId);

    /** A Gradle build: the verified snapshot, read as a JVM of {@code javaFeature} loads it. */
    static BuildAnchors gradle(@Nullable HostSpec spec, HostSnapshot snapshot, int javaFeature) {
        return new BuildAnchors() {
            @Override
            public List<String> describedContracts() throws JoustAnchors.Refused {
                return JoustAnchors.describedContracts(snapshot);
            }

            @Override
            public JsonNode description(String contract) throws JoustAnchors.Refused {
                var copies = snapshot.anchorsNamed("META-INF/joust/" + contract + ".json");
                if (copies.isEmpty()) throw new JoustAnchors.Refused("no description of " + contract + " in the build");
                try {
                    return JoustAnchors.parseResource(copies.get(0).bytes());
                } catch (com.bloxbean.intelliada.idea.joust.host.HostJson.Malformed m) {
                    throw new JoustAnchors.Refused("the description of " + contract + " is not valid JSON");
                }
            }

            @Override
            public JoustAnchors.ContractScript contractScript(String contract) throws JoustAnchors.Refused {
                if (javaFeature < 9) throw new JoustAnchors.Refused("the launch JDK is unknown");
                return JoustAnchors.contractScript(snapshot, contract, javaFeature);
            }

            @Override
            public JoustAnchors.Anchors derive(String contract, int networkId) throws JoustAnchors.Refused {
                if (javaFeature < 9) throw new JoustAnchors.Refused("the launch JDK is unknown");
                return JoustAnchors.derive(snapshot, contract, networkId, javaFeature);
            }

            @Override
            public JoustSigningGate.Gate gate(JsonNode initialize, int networkId) {
                if (spec == null) return new JoustSigningGate.Gate(false, "read-only: the launch spec is unknown", java.util.Map.of());
                return JoustSigningGate.evaluate(JoustVersionPolicy.reviewed(), spec, snapshot, initialize, networkId, javaFeature);
            }
        };
    }
}
