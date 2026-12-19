package org.yanoproject.x.proofs.onchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.Address;
import org.julclang.ledger.Credential;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.PolicyId;
import org.julclang.ledger.ScriptHash;
import org.julclang.ledger.TokenName;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.TxOutRef;
import org.julclang.ledger.Value;
import org.julclang.testkit.ScriptContextTestBuilder;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.proofs.MpfNormalizedProof;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** Data encodings, anchor contexts and a small entry-writing chain shared by the ADR-071 M1b on-chain tests. */
final class EntryOnChainFixtures {
    static final byte[] THREAD_POLICY = filled(0x31, 28);
    static final byte[] THREAD_ASSET = "anchor".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ANCHOR_SCRIPT = filled(0x32, 28);
    static final byte[] GENESIS = filled(0x33, 32);
    static final byte[] APPLICATION = "records".getBytes(StandardCharsets.US_ASCII);
    static final byte[] PROFILE = "mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] FINGERPRINT = filled(0x44, 32);
    /** Conway mainnet {@code maxTxExecutionUnits} at test time. */
    static final long MAX_TX_CPU = 10_000_000_000L;
    static final long MAX_TX_MEM = 16_500_000L;
    static final long MAX_TX_BYTES = 16_384L;

    private EntryOnChainFixtures() {
    }

    /** The anchor identity parameters, in the order every anchor validator declares them, then {@code extra}. */
    static PlutusData[] anchorParams(PlutusData... extra) {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(THREAD_POLICY),
                PlutusData.bytes(THREAD_ASSET), PlutusData.bytes(ANCHOR_SCRIPT), PlutusData.bytes(GENESIS),
                PlutusData.bytes(APPLICATION), PlutusData.bytes(PROFILE), PlutusData.bytes(FINGERPRINT)));
        params.addAll(List.of(extra));
        return params.toArray(PlutusData[]::new);
    }

    static Program apply(Program program, PlutusData... params) {
        return program.applyParams(params);
    }

    /** A spending context whose one reference input is the anchor thread UTxO holding {@code anchorDatum}. */
    static PlutusData context(ScriptContextTestBuilder builder, PlutusData anchorDatum, PlutusData redeemer) {
        Address address = new Address(new Credential.ScriptCredential(new ScriptHash(ANCHOR_SCRIPT)),
                Optional.empty());
        Value value = Value.lovelace(BigInteger.valueOf(2_000_000L)).merge(Value.singleton(
                new PolicyId(THREAD_POLICY), new TokenName(THREAD_ASSET), BigInteger.ONE));
        TxInInfo anchor = new TxInInfo(new TxOutRef(new TxId(filled(0x36, 32)), BigInteger.ZERO),
                new TxOut(address, value, new OutputDatum.OutputDatumInline(anchorDatum), Optional.empty()));
        return builder.redeemer(redeemer).referenceInput(anchor).buildPlutusData();
    }

    /** {@code Constr(0, [version, chain, genesis, app, profile, fingerprint, height, hash, root, keys, t, (at)])}. */
    static PlutusData anchorDatum(int version, long height, byte[] stateRoot) {
        List<PlutusData> fields = new ArrayList<>(List.of(
                PlutusData.integer(version), PlutusData.bytes("records-chain".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(GENESIS), PlutusData.bytes(APPLICATION), PlutusData.bytes(PROFILE),
                PlutusData.bytes(FINGERPRINT), PlutusData.integer(height), PlutusData.bytes(filled(0x34, 32)),
                PlutusData.bytes(stateRoot), PlutusData.list(PlutusData.bytes(filled(0x35, 32))),
                PlutusData.integer(1)));
        if (version != 1) {
            fields.add(PlutusData.integer(1_700_000_000_000L));
        }
        return PlutusData.constr(0, fields.toArray(new PlutusData[0]));
    }

    /** {@code EntryProof(value, leafSuffix, folds)}. */
    static PlutusData entryProof(byte[] value, byte[] leafSuffix, PlutusData folds) {
        return PlutusData.constr(0, PlutusData.bytes(value), PlutusData.bytes(leafSuffix), folds);
    }

    /** The entry proof of a real inclusion proof, which must be for an entry key. */
    static PlutusData entryProof(MpfNormalizedProof proof) {
        return entryProof(proof.value(), proof.leafSuffix(), MpfTestTrie.foldsData(proof.folds()));
    }

    /** {@code MpfOnChainVerifier.Proof(key, value, leafSuffix, folds)}. */
    static PlutusData stateProof(MpfNormalizedProof proof) {
        return PlutusData.constr(0, PlutusData.bytes(proof.key()), PlutusData.bytes(proof.value()),
                PlutusData.bytes(proof.leafSuffix()), MpfTestTrie.foldsData(proof.folds()));
    }

    /** {@code BlockOutcomeOnChainVerifier.Claim}. */
    static PlutusData outcomeClaim(PlutusData entryProof, long height, long ordinal, byte[] source, byte[] lookupKey,
                                   byte[] body, List<PlutusData> path) {
        return PlutusData.constr(0, entryProof, PlutusData.integer(height), PlutusData.integer(ordinal),
                PlutusData.bytes(source), PlutusData.bytes(lookupKey), PlutusData.bytes(body),
                PlutusData.list(path.toArray(PlutusData[]::new)));
    }

    /** One {@code Step(side, sibling)}; side 0 left, 1 right, 2 pass-through. */
    static PlutusData step(long side, byte[] sibling) {
        return PlutusData.constr(0, PlutusData.integer(side), PlutusData.bytes(sibling));
    }

    /** The on-chain path of an off-chain {@code ListCommitment} proof. */
    static List<PlutusData> path(List<EffectProofStep> steps) {
        List<PlutusData> result = new ArrayList<>();
        for (EffectProofStep step : steps) {
            result.add(step(switch (step.side()) {
                case LEFT -> 0;
                case RIGHT -> 1;
                case PASS_THROUGH -> 2;
            }, step.siblingHash()));
        }
        return result;
    }

    /** {@code HistoricalStateOnChainVerifier.Claim} or {@code AbsenceClaim}. */
    static PlutusData historicalClaim(PlutusData nextEntryProof, long height, PlutusData stateProof) {
        return PlutusData.constr(0, nextEntryProof, PlutusData.integer(height), stateProof);
    }

    static byte[] leafSuffix(byte[] key) {
        byte[] suffix = new byte[33];
        suffix[0] = (byte) 0xff;
        System.arraycopy(Blake2bUtil.blake2bHash256(key), 0, suffix, 1, 32);
        return suffix;
    }

    static byte[] singleLeafRoot(byte[] key, byte[] value) {
        return Blake2bUtil.blake2bHash256(concat(leafSuffix(key), Blake2bUtil.blake2bHash256(value)));
    }

    static JsonNode vectors() {
        try (InputStream input = EntryOnChainFixtures.class.getResourceAsStream("/adr071/onchain-vectors-v1.json")) {
            return new ObjectMapper().readTree(input);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] concat(byte[] left, byte[] right) {
        byte[] result = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }

    static byte[] filled(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }

    /**
     * A chain that writes the per-block entry the way the core kernel does: block {@code h} applies its
     * application writes, then {@code entry(h)} with {@code parentStateRoot = stateRoot(h - 1)}.
     *
     * <p>{@code balances/alice} holds {@code 1000 + h} after block {@code h}; {@code balances/bob} is created by
     * block {@link #BOB_CREATED}. Every block is replayed from genesis, so {@link #at} is the trie version a node
     * holds at that height, independent of any later block.</p>
     */
    static final class EntryChain {
        static final byte[] ALICE = "balances/alice".getBytes(StandardCharsets.US_ASCII);
        static final byte[] BOB = "balances/bob".getBytes(StandardCharsets.US_ASCII);
        static final int BOB_CREATED = 5;

        private EntryChain() {
        }

        /** The trie after block {@code height} (0 = genesis), over {@code fillers} unrelated keys. */
        static MpfTestTrie at(int height, int fillers) {
            MpfTestTrie trie = MpfTestTrie.of("filler/", fillers);
            for (int h = 1; h <= height; h++) {
                byte[] parent = trie.root();
                trie.put(ALICE, balance(1000 + h));
                if (h == BOB_CREATED) {
                    trie.put(BOB, balance(7));
                }
                trie.put(FinalizedBlockMessageRootIndex.blockKey(h), entry(h, parent));
            }
            return trie;
        }

        static byte[] entry(long height, byte[] parentStateRoot) {
            return new FinalizedBlockMessageRootIndex.BlockRecord(
                    Blake2bUtil.blake2bHash256(("messages-" + height).getBytes(StandardCharsets.US_ASCII)), 1,
                    new byte[32], 0, 1_700_000_000_000L + height * 1_000, parentStateRoot).canonicalBytes();
        }

        /** CBOR {@code [1, amount]}. */
        static byte[] balance(int amount) {
            return org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter.encode(writer ->
                    writer.writeArrayHeader(2).writeUint(1).writeUint(amount));
        }
    }
}
