package org.yanoproject.x.proofs.onchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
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
import org.julclang.testkit.ContractTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.lang.reflect.RecordComponent;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** The reference validator verifies the same message proof under a v1 and a v2 anchor datum. */
class BlockMessageRootAnchorValidatorTest extends ContractTest {
    private static final byte[] THREAD_POLICY = filled(0x31, 28);
    private static final byte[] THREAD_ASSET = "anchor".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ANCHOR_SCRIPT = filled(0x32, 28);
    private static final byte[] GENESIS = filled(0x33, 32);
    private static final byte[] APPLICATION = "records".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROFILE = "mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FINGERPRINT = filled(0x44, 32);
    private static final long HEIGHT = 9;
    private static final byte[] MESSAGE_ID = filled(7, 32);

    @BeforeAll
    static void crypto() {
        initCrypto();
    }

    @Test
    void acceptsTheMessageProofUnderV1AndV2AnchorDatums() {
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(HEIGHT);
        byte[] value = new FinalizedBlockMessageRootIndex.BlockRecord(MESSAGE_ID, 1, new byte[32], 0, 1_000L,
                filled(0x45, 32)).canonicalBytes();
        byte[] root = leafRoot(key, value);
        Program program = program();
        for (int version : List.of(1, 2)) {
            assertSuccess(evaluate(program, context(anchorDatum(version, root), claim(value, HEIGHT))));
            byte[] otherRoot = root.clone();
            otherRoot[0] ^= 1;
            assertFailure(evaluate(program, context(anchorDatum(version, otherRoot), claim(value, HEIGHT))));
            // I11: the key is derived from the claimed height, so another height finds no entry there.
            assertFailure(evaluate(program, context(anchorDatum(version, root), claim(value, HEIGHT + 1))));
        }
        assertFailure(evaluate(program, context(anchorDatum(3, root), claim(value, HEIGHT))));
    }

    private Program program() {
        return compileValidator(BlockMessageRootAnchorValidator.class).program().applyParams(
                PlutusData.bytes(THREAD_POLICY), PlutusData.bytes(THREAD_ASSET), PlutusData.bytes(ANCHOR_SCRIPT),
                PlutusData.bytes(GENESIS), PlutusData.bytes(APPLICATION), PlutusData.bytes(PROFILE),
                PlutusData.bytes(FINGERPRINT));
    }

    private PlutusData context(PlutusData anchorDatum, PlutusData claim) {
        Address address = new Address(new Credential.ScriptCredential(new ScriptHash(ANCHOR_SCRIPT)),
                Optional.empty());
        Value value = Value.lovelace(BigInteger.valueOf(2_000_000L)).merge(Value.singleton(
                new PolicyId(THREAD_POLICY), new TokenName(THREAD_ASSET), BigInteger.ONE));
        TxInInfo anchor = new TxInInfo(new TxOutRef(new TxId(filled(0x36, 32)), BigInteger.ZERO),
                new TxOut(address, value, new OutputDatum.OutputDatumInline(anchorDatum), Optional.empty()));
        return spendingContext(new TxOutRef(new TxId(filled(0x61, 32)), BigInteger.ZERO), PlutusData.UNIT)
                .redeemer(claim).referenceInput(anchor).buildPlutusData();
    }

    /** {@code Constr(0, [version, chain, genesis, app, profile, fingerprint, height, hash, root, keys, t, (at)])}. */
    private static PlutusData anchorDatum(int version, byte[] stateRoot) {
        List<PlutusData> fields = new ArrayList<>(List.of(
                PlutusData.integer(version), PlutusData.bytes("records-chain".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(GENESIS), PlutusData.bytes(APPLICATION), PlutusData.bytes(PROFILE),
                PlutusData.bytes(FINGERPRINT), PlutusData.integer(42), PlutusData.bytes(filled(0x34, 32)),
                PlutusData.bytes(stateRoot), PlutusData.list(PlutusData.bytes(filled(0x35, 32))),
                PlutusData.integer(1)));
        if (version != 1) {
            fields.add(PlutusData.integer(1_700_000_000_000L));
        }
        return PlutusData.constr(0, fields.toArray(new PlutusData[0]));
    }

    /** Built from the record components, so the redeemer follows the verifier's claim shape; it carries no key. */
    private static PlutusData claim(byte[] value, long height) {
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(HEIGHT);
        List<PlutusData> fields = new ArrayList<>();
        for (RecordComponent component : BlockMessageRootOnChainVerifier.Claim.class.getRecordComponents()) {
            fields.add(switch (component.getName()) {
                case "entryProof" -> PlutusData.constr(0, PlutusData.bytes(value),
                        PlutusData.bytes(leafSuffix(key)), PlutusData.list());
                case "height" -> PlutusData.integer(height);
                case "messageId" -> PlutusData.bytes(MESSAGE_ID);
                case "messageIndex" -> PlutusData.integer(0);
                case "siblings" -> PlutusData.list();
                default -> throw new IllegalStateException("unexpected claim field " + component.getName());
            });
        }
        return PlutusData.constr(0, fields.toArray(new PlutusData[0]));
    }

    private static byte[] leafSuffix(byte[] key) {
        byte[] suffix = new byte[33];
        suffix[0] = (byte) 0xff;
        System.arraycopy(Blake2bUtil.blake2bHash256(key), 0, suffix, 1, 32);
        return suffix;
    }

    private static byte[] leafRoot(byte[] key, byte[] value) {
        byte[] suffix = leafSuffix(key);
        byte[] valueHash = Blake2bUtil.blake2bHash256(value);
        byte[] material = Arrays.copyOf(suffix, suffix.length + valueHash.length);
        System.arraycopy(valueHash, 0, material, suffix.length, valueHash.length);
        return Blake2bUtil.blake2bHash256(material);
    }

    private static byte[] filled(int value, int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
