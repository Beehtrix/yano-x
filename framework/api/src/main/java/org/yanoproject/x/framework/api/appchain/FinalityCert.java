package org.yanoproject.x.framework.api.appchain;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Threshold signature certificate over the domain-separated commit digest. A block is APP_FINAL
 * once its cert carries signatures from at least the configured threshold of
 * distinct group members. Every signature is verified against the membership
 * registry — no trust-by-mode shortcuts (ADR app-layer/005 D2).
 *
 * <p>The signatures sign {@code commit(height, certifyingView, context, blockHash, valueHash)}
 * (ADR-068 D6). Scheme 0 certifies the view in the block header and carries no view. Scheme 1
 * carries the view it was signed in, which must be greater than the header view: a recovered
 * value keeps its origin block, so its header view is the origin view while the quorum that
 * finalized it voted in a later view (ADR-068 D2, D5). Each certificate has exactly one
 * encoding: scheme 1 is never used when the certifying view equals the header view.
 *
 * @param scheme     {@link #SCHEME_ED25519} or {@link #SCHEME_ED25519_CERTIFIED_VIEW}
 * @param view       the certifying view for scheme 1; always 0 (not encoded) for any other scheme
 * @param signatures member signatures, deduplicated by signer; scheme 1 orders them by unsigned signer bytes
 */
public record FinalityCert(int scheme, long view, List<Signature> signatures) {

    /** Ed25519 threshold signatures; the certifying view is the header view. */
    public static final int SCHEME_ED25519 = 0;
    /** Ed25519 threshold signatures signed in {@link #view()}, which is greater than the header view. */
    public static final int SCHEME_ED25519_CERTIFIED_VIEW = 1;

    public FinalityCert {
        if (scheme == SCHEME_ED25519_CERTIFIED_VIEW ? view < 1 : view != 0) {
            throw new IllegalArgumentException("Invalid finality certificate view for scheme " + scheme);
        }
        signatures = signatures != null ? List.copyOf(signatures) : List.of();
        if (scheme == SCHEME_ED25519_CERTIFIED_VIEW) {
            // Scheme 1 has one signature order: ascending unsigned signer bytes, as quorum certificates
            // carry them. A decoder re-encodes in this order, so other orders are not canonical. Scheme 0
            // keeps the order each member collected, as every stored v3 block has it.
            signatures = signatures.stream()
                    .sorted(Comparator.comparing(Signature::signer, Arrays::compareUnsigned))
                    .toList();
            for (int index = 1; index < signatures.size(); index++) {
                if (Arrays.equals(signatures.get(index - 1).signer(), signatures.get(index).signer())) {
                    throw new IllegalArgumentException("Duplicate scheme-1 finality certificate signer");
                }
            }
        }
    }

    /** A certificate of a scheme that carries no view. */
    public FinalityCert(int scheme, List<Signature> signatures) {
        this(scheme, 0, signatures);
    }

    public static FinalityCert empty() {
        return new FinalityCert(SCHEME_ED25519, List.of());
    }

    /**
     * The canonical certificate for signatures signed in {@code certifyingView} over a block whose
     * header view is {@code headerView}: scheme 0 when the views are equal, scheme 1 otherwise.
     */
    public static FinalityCert of(long headerView, long certifyingView, List<Signature> signatures) {
        if (headerView < 0 || certifyingView < headerView) {
            throw new IllegalArgumentException("Certifying view precedes the header view");
        }
        return certifyingView == headerView
                ? new FinalityCert(SCHEME_ED25519, signatures)
                : new FinalityCert(SCHEME_ED25519_CERTIFIED_VIEW, certifyingView, signatures);
    }

    /** True for the schemes this release verifies. */
    public boolean supportedScheme() {
        return scheme == SCHEME_ED25519 || scheme == SCHEME_ED25519_CERTIFIED_VIEW;
    }

    /** True when this certificate is canonical for a block whose header view is {@code headerView}. */
    public boolean canonicalFor(long headerView) {
        return scheme != SCHEME_ED25519_CERTIFIED_VIEW || view > headerView;
    }

    /**
     * The view this certificate's signatures were signed in (ADR-068 D6): the header view for
     * scheme 0, {@link #view()} for scheme 1.
     *
     * @throws IllegalArgumentException for an unsupported scheme, or a scheme-1 certificate whose
     *                                  view does not exceed the header view
     */
    public long certifyingView(long headerView) {
        if (!supportedScheme() || !canonicalFor(headerView)) {
            throw new IllegalArgumentException("Finality certificate does not certify a view of this block");
        }
        return scheme == SCHEME_ED25519_CERTIFIED_VIEW ? view : headerView;
    }

    public record Signature(byte[] signer, byte[] signature) {
        public Signature {
            Objects.requireNonNull(signer, "signer");
            Objects.requireNonNull(signature, "signature");
            signer = signer.clone();
            signature = signature.clone();
        }

        @Override
        public byte[] signer() {
            return signer.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }
}
