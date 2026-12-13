package org.yanoproject.x.assetpayments.contracts;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.walletauth.CoseSign1Verifier;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * ADR-066 D6a: a KYC attestation, the body of a message on {@link #TOPIC}.
 *
 * <pre>
 * KycAttestationV1 = [domain_id(32), account(28), verifier(28), seq, issued_at_ms, expires_at_ms, claims_hash(32),
 *                     cose_sign1 : bytes, cose_key : bytes]
 * </pre>
 *
 * <p>The verifier's CIP-8 signature ({@code COSE_Sign1}, CIP-30 {@code signData}) covers the canonical
 * {@link Body} bytes {@code [domain_id, account, verifier, seq, issued_at_ms, expires_at_ms, claims_hash]}; the first
 * seven elements of the message are exactly that body. {@code domain_id} is the chain's {@code GatewayDomain} id,
 * {@code verifier} the hash of the signing key, {@code seq} the verifier's monotonic sequence for the
 * {@code (account, verifier)} pair, and {@code expires_at_ms = 0} a revocation. {@code claims_hash} commits to the
 * verifier's own record; no personal data is carried (I65).
 *
 * <p>Client use: build a {@link Body}, have the verifier sign {@link Body#encode()}, and submit
 * {@link #assemble(Body, byte[], byte[])}'s {@link #encode() bytes} on {@link #TOPIC}.
 */
public record KycAttestationV1(Body body, byte[] coseSign1, byte[] coseKey) {
    public static final String TOPIC = "asset-payments.kyc";

    public KycAttestationV1 {
        Objects.requireNonNull(body, "body");
        if (coseSign1 == null || coseSign1.length == 0 || coseSign1.length > IssuerCommandV1.MAX_PART_BYTES
                || coseKey == null || coseKey.length == 0 || coseKey.length > IssuerCommandV1.MAX_PART_BYTES) {
            throw new IllegalArgumentException("COSE parts are 1-" + IssuerCommandV1.MAX_PART_BYTES + " bytes");
        }
        coseSign1 = coseSign1.clone();
        coseKey = coseKey.clone();
    }

    public static KycAttestationV1 assemble(Body body, byte[] coseSign1, byte[] coseKey) {
        return new KycAttestationV1(body, coseSign1, coseKey);
    }

    @Override public byte[] coseSign1() { return coseSign1.clone(); }
    @Override public byte[] coseKey() { return coseKey.clone(); }

    /**
     * The verified body: the signature verifies, its payload is exactly this message's body, and the signing key's
     * hash is the body's {@code verifier}. Throws {@code WalletAuthException} or {@link IllegalArgumentException}
     * otherwise.
     */
    public CoseSign1Verifier.Verified verify() {
        CoseSign1Verifier.Verified verified = CoseSign1Verifier.verify(coseSign1, coseKey);
        if (!Arrays.equals(verified.payload(), body.encode())) {
            throw new IllegalArgumentException("the signature does not cover this attestation");
        }
        if (!Arrays.equals(verified.credential().keyHash(), body.verifier())) {
            throw new IllegalArgumentException("the attestation is not signed by its verifier");
        }
        return verified;
    }

    public byte[] encode() {
        Array array = new Array();
        body.item().getDataItems().forEach(array::add);
        array.add(AssetCbor.bstr(coseSign1));
        array.add(AssetCbor.bstr(coseKey));
        return AssetCbor.encode(array);
    }

    public static KycAttestationV1 decode(byte[] bytes) {
        List<DataItem> items = AssetCbor.decodeArray(bytes, 9).getDataItems();
        Array body = new Array();
        items.subList(0, 7).forEach(body::add);
        try {
            return new KycAttestationV1(Body.of(body), AssetCbor.bytes(items.get(7), 1, IssuerCommandV1.MAX_PART_BYTES),
                    AssetCbor.bytes(items.get(8), 1, IssuerCommandV1.MAX_PART_BYTES));
        } catch (IllegalArgumentException invalid) {
            throw AssetCbor.malformed(invalid.getMessage());
        }
    }

    /** The signed statement, {@code [domain_id, account, verifier, seq, issued_at_ms, expires_at_ms, claims_hash]}. */
    public record Body(Hash32 domainId, byte[] account, byte[] verifier, long seq, long issuedAtMs, long expiresAtMs,
                       Hash32 claimsHash) {
        public Body {
            Objects.requireNonNull(domainId, "domain id");
            account = AssetPaymentsContract.requireAccount(account).clone();
            if (verifier == null || verifier.length != 28) throw new IllegalArgumentException("verifier is 28 bytes");
            verifier = verifier.clone();
            Objects.requireNonNull(claimsHash, "claims hash");
            if (seq < 0 || issuedAtMs < 0 || expiresAtMs < 0) {
                throw new IllegalArgumentException("seq and times are non-negative");
            }
        }

        @Override public byte[] account() { return account.clone(); }
        @Override public byte[] verifier() { return verifier.clone(); }

        /** {@code expires_at_ms = 0}: the verifier revokes the pair. */
        public boolean revocation() {
            return expiresAtMs == 0;
        }

        /** The canonical bytes the verifier signs. */
        public byte[] encode() {
            return AssetCbor.encode(item());
        }

        public static Body decode(byte[] bytes) {
            return of(AssetCbor.decodeArray(bytes, 7));
        }

        Array item() {
            Array array = new Array();
            array.add(AssetCbor.bstr(domainId.bytes()));
            array.add(AssetCbor.bstr(account));
            array.add(AssetCbor.bstr(verifier));
            array.add(AssetCbor.uint(seq));
            array.add(AssetCbor.uint(issuedAtMs));
            array.add(AssetCbor.uint(expiresAtMs));
            array.add(AssetCbor.bstr(claimsHash.bytes()));
            return array;
        }

        static Body of(DataItem item) {
            List<DataItem> fields = AssetCbor.array(item, 7, 7).getDataItems();
            try {
                return new Body(Hash32.of(AssetCbor.bytes(fields.get(0), 32, 32)),
                        AssetCbor.bytes(fields.get(1), 28, 28),
                        AssetCbor.bytes(fields.get(2), 28, 28), AssetCbor.uintLong(fields.get(3)),
                        AssetCbor.uintLong(fields.get(4)), AssetCbor.uintLong(fields.get(5)),
                        Hash32.of(AssetCbor.bytes(fields.get(6), 32, 32)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Body that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }
    }

    /**
     * D6a: {@code ap/kyc/<AccountId>/<verifier>}, {@code [1, account(28), verifier(28), seq, issued_at_ms,
     * expires_at_ms, claims_hash(32)]}: the latest attestation or revocation of the pair, by {@code seq}. These are the
     * only fields stored (I65); the signature is checked, not kept.
     */
    public record EntryV1(byte[] account, byte[] verifier, long seq, long issuedAtMs, long expiresAtMs,
                          Hash32 claimsHash) {
        public EntryV1 {
            account = AssetPaymentsContract.requireAccount(account).clone();
            if (verifier == null || verifier.length != 28) throw new IllegalArgumentException("verifier is 28 bytes");
            verifier = verifier.clone();
            Objects.requireNonNull(claimsHash, "claims hash");
            if (seq < 0 || issuedAtMs < 0 || expiresAtMs < 0) {
                throw new IllegalArgumentException("seq and times are non-negative");
            }
        }

        public static EntryV1 of(Body body) {
            return new EntryV1(body.account(), body.verifier(), body.seq(), body.issuedAtMs(), body.expiresAtMs(),
                    body.claimsHash());
        }

        @Override public byte[] account() { return account.clone(); }
        @Override public byte[] verifier() { return verifier.clone(); }

        public boolean revoked() {
            return expiresAtMs == 0;
        }

        /** Verified at {@code blockTimeMs}: not revoked and expiring strictly after it (D6a). */
        public boolean validAt(long blockTimeMs) {
            return expiresAtMs > blockTimeMs;
        }

        public byte[] encode() {
            Array array = new Array();
            array.add(AssetCbor.uint(1));
            array.add(AssetCbor.bstr(account));
            array.add(AssetCbor.bstr(verifier));
            array.add(AssetCbor.uint(seq));
            array.add(AssetCbor.uint(issuedAtMs));
            array.add(AssetCbor.uint(expiresAtMs));
            array.add(AssetCbor.bstr(claimsHash.bytes()));
            return AssetCbor.encode(array);
        }

        public static EntryV1 decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 7).getDataItems();
            if (AssetCbor.uintLong(items.get(0)) != 1) throw AssetCbor.malformed("KYC entry version");
            try {
                return new EntryV1(AssetCbor.bytes(items.get(1), 28, 28), AssetCbor.bytes(items.get(2), 28, 28),
                        AssetCbor.uintLong(items.get(3)), AssetCbor.uintLong(items.get(4)),
                        AssetCbor.uintLong(items.get(5)), Hash32.of(AssetCbor.bytes(items.get(6), 32, 32)));
            } catch (IllegalArgumentException invalid) {
                throw AssetCbor.malformed(invalid.getMessage());
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EntryV1 that && Arrays.equals(encode(), that.encode());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(encode());
        }
    }
}
