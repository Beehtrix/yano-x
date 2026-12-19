package org.yanoproject.x.roles.contracts.internal;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.ed25519.differential.Ed25519Differential;

/**
 * {@link RoleWorkflowEd25519} against the earlier dual profile (the JDK's SunEC verifier and CCL's verifier both
 * accepting, under CCL's default configuration), over published edge-case vectors and a seeded
 * random and mutated corpus. They must agree on every input (ADR-059 D13 §1).
 */
class RoleWorkflowEd25519DifferentialTest {
    @Test
    void agreesWithTheDualProfileOnPublishedVectors() {
        Ed25519Differential.assertAgreesOnPublishedVectors(RoleWorkflowEd25519::verify);
    }

    @Test
    void agreesWithTheDualProfileOnAGeneratedCorpus() {
        Ed25519Differential.assertAgreesOnGeneratedCorpus(RoleWorkflowEd25519::verify);
    }

    @Test
    void rejectsMalformedArgumentsAsTheDualProfileDoes() {
        Ed25519Differential.assertAgreesOnMalformedArguments(RoleWorkflowEd25519::verify);
    }
}
