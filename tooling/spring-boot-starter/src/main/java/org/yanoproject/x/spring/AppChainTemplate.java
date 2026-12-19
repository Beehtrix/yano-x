package org.yanoproject.x.spring;

import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.client.Hex;
import org.yanoproject.x.client.MessageProofVerifier;
import org.yanoproject.x.client.ProofVerifier;
import org.yanoproject.x.framework.api.appchain.proof.ProofLabVocabulary;
import org.yanoproject.x.framework.api.appchain.state.StateProof;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Function;

/**
 * Spring-friendly facade over {@link AppChainClient} (ADR app-layer/006 E1.4):
 * submit and read app-chain records with one injected bean.
 * For anything not covered here, {@link #client()} exposes the full SDK.
 */
public class AppChainTemplate {

    private final AppChainClient client;

    public AppChainTemplate(AppChainClient client) {
        this.client = client;
    }

    /** The underlying SDK client. */
    public AppChainClient client() {
        return client;
    }

    /** Submit a UTF-8 text body; returns the message id (hex). */
    public String send(String topic, String body) {
        return client.submitText(topic, body).messageId();
    }

    /** Submit an opaque body; returns the message id (hex). */
    public String send(String topic, byte[] body) {
        return client.submit(topic, body).messageId();
    }

    /** Submit a typed payload via an encoder (e.g. {@code codec::encode}). */
    public <T> String send(String topic, T payload, Function<T, byte[]> encoder) {
        return client.submitTyped(topic, payload, encoder).messageId();
    }

    /** Current tip (height + state root). */
    public AppChainClient.Tip tip() {
        return client.tip();
    }

    /**
     * Fetch the inclusion proof for a state key and check its internal proof/root
     * consistency. Empty when the key has no committed entry. Callers requiring
     * authenticity must verify against an independently trusted root or finality
     * context through {@link ProofVerifier}.
     *
     * @return the verified proof, or empty when the key is absent
     * @throws IllegalStateException when the node returned a proof that FAILS
     *         verification — a tamper signal, deliberately distinct from
     *         "no entry" so it can be alerted on, never swallowed
     */
    public Optional<AppChainClient.Proof> verifiedProof(byte[] stateKey) {
        Optional<AppChainClient.Proof> proof = client.proof(stateKey);
        if (proof.isPresent() && !ProofVerifier.verifyInternalConsistency(proof.get())) {
            throw new IllegalStateException("MPF proof verification FAILED for key "
                    + Hex.encode(stateKey) + " — the node returned a tampered/invalid proof");
        }
        return proof;
    }

    /** Convenience: verified proof for a UTF-8 string key. */
    public Optional<AppChainClient.Proof> verifiedProof(String stateKey) {
        return verifiedProof(stateKey.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The proof that a message is finalized (ADR-071): its path to its block's {@code messagesRoot} and the proof of
     * that block's entry, checked with {@link MessageProofVerifier} against the identity and state root this node
     * reports. Like {@link #verifiedProof(byte[])}, this is internal consistency only: for authenticity use
     * {@link #verifiedMessageProof(String, MessageProofVerifier.TrustContext)} with a root you trust.
     *
     * @return the verification result, or empty when the message is not finalized on this node
     * @throws IllegalStateException when the node's answers do not bind the message to its block's entry, a tamper
     *         signal distinct from "not finalized"
     */
    public Optional<MessageProofVerifier.Result> verifiedMessageProof(String messageIdHex) {
        return client.messageProofPackage(Hex.decode(messageIdHex)).map(proofPackage -> {
            StateProof entry = proofPackage.blockMessageRootProof().proof();
            var trust = new MessageProofVerifier.TrustContext(proofPackage.chainId(),
                    proofPackage.applicationIdentity(), entry.snapshot().height(), entry.snapshot().stateRoot(), null,
                    ProofLabVocabulary.TrustLevel.INTERNAL_CONSISTENCY_ONLY, null);
            MessageProofVerifier.Result result = MessageProofVerifier.verify(proofPackage, trust);
            if (!result.messageIncluded() || !result.messageRootStateBound()) {
                throw tampered(messageIdHex);
            }
            return result;
        });
    }

    /**
     * The proof that a message is finalized, verified with {@link MessageProofVerifier} against {@code trust}: the
     * block's entry is proven under the root at {@code trust.height()}, which must be a height the node retains.
     *
     * @return the accepted result, or empty when the message is not finalized on this node
     * @throws IllegalStateException when the node's answers are not accepted against {@code trust}
     */
    public Optional<MessageProofVerifier.Result> verifiedMessageProof(String messageIdHex,
                                                                      MessageProofVerifier.TrustContext trust) {
        return client.messageProofPackage(Hex.decode(messageIdHex), trust.height()).map(proofPackage -> {
            MessageProofVerifier.Result result = MessageProofVerifier.verify(proofPackage, trust);
            if (!result.accepted()) {
                throw tampered(messageIdHex);
            }
            return result;
        });
    }

    private static IllegalStateException tampered(String messageIdHex) {
        return new IllegalStateException("Message proof verification FAILED for " + messageIdHex
                + " — the node's path and block entry do not prove it");
    }
}
