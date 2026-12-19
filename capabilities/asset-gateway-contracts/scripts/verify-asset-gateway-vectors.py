#!/usr/bin/env python3
"""Independent verifier for the ADR-059 golden vectors (M1 V1/V2 and the M3 deposit vectors).

It shares no code with the Java implementation. It has its own minimal deterministic CBOR
encoder (definite arrays, byte strings, text strings, unsigned integers, shortest form) and uses
hashlib.blake2b. Every committed vector is recomputed from the same documented inputs and
compared byte for byte. The M3 deposit vectors (Plutus-Data deposit datum, canonical Cardano
value, deposit claim and record) live in deposit-vectors.properties beside the golden vectors and
are recomputed the same way; deposit-datum-negative-vectors.properties must all be rejected by an
independent Plutus-Data reader. The ADR-065 OV1 open-vault vectors (OpenVaultId, lane ids, the lane
datums, the open deposit claim, the held/claimed/released records, the open payout form and the
exit-mode claim) live in open-vault-vectors.properties and are recomputed the same way. The ADR-059 M4a
forced-withdrawal vectors (request id, ForcedWithdrawalV1 datum, asset-forced-withdrawal-v1 claims) live in
forced-vectors.properties.
Usage: verify-asset-gateway-vectors.py <golden-vectors.properties>
"""
import hashlib
import sys

try:  # optional second oracle; the stdlib-only checks below always run
    import cbor2
except ImportError:  # pragma: no cover
    cbor2 = None

POLICY = bytes.fromhex("f0ff48bbb7bbe9d59a40f1ce90e9e9d0ff5002ec48f232b49ca0fb9a")
GENESIS = bytes.fromhex("6c1f3b1f9e5d2a0c4b8e7d6a5f4e3d2c1b0a99887766554433221100ffeeddcc")
TX = bytes.fromhex("8d3f1c0e2b4a69788796a5b4c3d2e1f00112233445566778899aabbccddeeff0")
KEY_HASH = bytes.fromhex("1c2b3a495867768594a3b2c1d0e0f00112233445566778899aabbcc0")
MAX_U64 = (1 << 64) - 1


def head(major, n):
    if n < 24:
        return bytes([(major << 5) | n])
    for size, extra in ((1, 24), (2, 25), (4, 26), (8, 27)):
        if n < (1 << (8 * size)):
            return bytes([(major << 5) | extra]) + n.to_bytes(size, "big")
    # Bignum uint (> 2^64 - 1) is never produced by these vectors.
    raise ValueError("integer too large for a plain CBOR head")


def enc(value):
    if isinstance(value, bool):
        raise TypeError("booleans are not part of the contract subset")
    if isinstance(value, int):
        if value < 0:
            raise ValueError("negative integers are not part of the contract subset")
        return head(0, value)
    if isinstance(value, (bytes, bytearray)):
        return head(2, len(value)) + bytes(value)
    if isinstance(value, str):
        raw = value.encode("utf-8")
        return head(3, len(raw)) + raw
    if isinstance(value, list):
        return head(4, len(value)) + b"".join(enc(item) for item in value)
    raise TypeError(type(value))


def canonical(obj):
    """Cross-check the hand-written encoder against cbor2 in canonical mode."""
    mine = enc(obj)
    if cbor2 is not None:
        theirs = cbor2.dumps(obj, canonical=True)
        assert mine == theirs, f"encoder disagreement: {mine.hex()} vs {theirs.hex()}"
    return mine


def b2b(tag, fields):
    return hashlib.blake2b(tag.encode("ascii") + canonical(fields), digest_size=32).digest()


def asset(policy, name):
    return [policy, name]


def value(entries):
    # entries: list of (policy, name, quantity); canonical order = order of encoded asset id
    triples = [[p, n, q] for (p, n, q) in entries if q != 0]
    triples.sort(key=lambda t: enc([t[0], t[1]]))
    return triples


def compute():
    out = {}
    ada = asset(b"", b"")
    usdm = asset(POLICY, b"USDM")
    empty = asset(POLICY, b"")
    ff = asset(POLICY, b"\xff")
    zz = asset(POLICY, b"\x00\x00")
    name32 = asset(POLICY, b"\x00" * 32)
    out["asset.ada"] = enc(ada).hex()
    out["asset.usdm"] = enc(usdm).hex()
    out["asset.empty-name"] = enc(empty).hex()
    out["asset.ff"] = enc(ff).hex()
    out["asset.0000"] = enc(zz).hex()
    out["asset.name32"] = enc(name32).hex()
    assert enc(ff) < enc(zz), "length-first order: ff sorts before 00 00"

    mixed = value([(b"", b"", 2_000_000), (POLICY, b"\x00\x00", 1),
                   (POLICY, b"\xff", MAX_U64), (POLICY, b"USDM", 49_504_950)])
    out["value.mixed"] = canonical(mixed).hex()
    out["value.empty"] = enc([]).hex()

    domain = b2b("yano-asset-gateway-domain-v1\0",
                 [0, 1, "payments-1", GENESIS, "asset-payments", "anchored-claim-vault-v1", 1])
    out["id.domain"] = domain.hex()
    ada_vault = b2b("yano-asset-gateway-vault-v1\0", [domain, ada, 0])
    usdm_vault = b2b("yano-asset-gateway-vault-v1\0", [domain, usdm, 0])
    out["id.vault.ada"] = ada_vault.hex()
    out["id.vault.usdm"] = usdm_vault.hex()
    out["id.deposit"] = b2b("yano-asset-gateway-deposit-v1\0", [usdm_vault, TX, 3]).hex()
    recipient = bytes.fromhex("61") + KEY_HASH
    claim_value = value([(POLICY, b"USDM", 49_504_950)])
    claim = b2b("yano-asset-gateway-claim-v1\0",
                [domain, usdm_vault, 0, b"w/1", recipient, claim_value, 1_200_000, 7])
    out["id.claim"] = claim.hex()
    out["id.intent"] = hashlib.blake2b(
        b"yano-asset-gateway-intent-v1\0" + bytes.fromhex("83010203"), digest_size=32).hexdigest()
    out["id.escape"] = hashlib.blake2b(b"escape\0" + usdm_vault + KEY_HASH, digest_size=32).hexdigest()
    out["id.forced"] = hashlib.blake2b(b"forced\0" + enc([TX, 300]), digest_size=32).hexdigest()
    out["leaf.claim"] = enc([1, claim, usdm_vault, 0, claim_value, 1_200_000, recipient,
                             1_234, 1_764_000_000_000]).hex()
    out["leaf.exit"] = enc([1, KEY_HASH, usdm_vault, 100, 1_150_770]).hex()
    out["leaf.domain-status"] = enc([1, 1, 1_234, 1_764_000_000_000, 86_400_000]).hex()

    # SWEEP_UNATTRIBUTED: withdrawal key = CBOR [tx_id, index]; token vault: every native asset plus the
    # lovelace as vault_lovelace; ADA vault: the lovelace as the ADA entry and vault_lovelace 0.
    foreign = bytes.fromhex("11" * 28)
    token_value = value([(POLICY, b"USDM", 40), (foreign, b"\x01", 5)])
    token_sweep = b2b("yano-asset-gateway-claim-v1\0",
                      [domain, usdm_vault, 1, enc([TX, 2]), recipient, token_value, 3_000_000, 5])
    out["id.claim.sweep-token"] = token_sweep.hex()
    out["leaf.claim.sweep-token"] = enc([1, token_sweep, usdm_vault, 1, token_value, 3_000_000, recipient,
                                         95, 1_764_000_000_000]).hex()
    ada_value = value([(b"", b"", 2_500_000), (foreign, b"\x01", 5)])
    ada_sweep = b2b("yano-asset-gateway-claim-v1\0",
                    [domain, ada_vault, 1, enc([TX, 4]), recipient, ada_value, 0, 6])
    out["id.claim.sweep-ada"] = ada_sweep.hex()
    out["leaf.claim.sweep-ada"] = enc([1, ada_sweep, ada_vault, 1, ada_value, 0, recipient,
                                       96, 1_764_000_000_000]).hex()
    # SweepPaidV1(claim_id) = Plutus Data Constr 4 [bytes]: tag 125, one-element list.
    out["datum.sweep-paid"] = (bytes.fromhex("d87d815820") + token_sweep).hex()
    return out


ACCOUNT = bytes.fromhex("a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c")
BLOCK = bytes.fromhex("b10c0000000000000000000000000000000000000000000000000000000000b1")
POLICY_B = bytes.fromhex("11" * 28)


def enc_map(entries):
    """Definite CBOR map, keys sorted by their encoded bytes (RFC 8949 4.2.1)."""
    pairs = sorted(((enc(k), enc_raw(v)) for k, v in entries), key=lambda kv: kv[0])
    return head(5, len(pairs)) + b"".join(k + v for k, v in pairs)


def enc_raw(value):
    return value if isinstance(value, RawCbor) else enc(value)


class RawCbor(bytes):
    """Already-encoded CBOR, embedded as is."""


def cardano_value(coin, assets):
    """value = coin / [coin, {policy: {name: qty}}] (Cardano ledger CDDL), canonical maps."""
    if not assets:
        return enc(coin)
    policies = {}
    for policy, name, qty in assets:
        policies.setdefault(policy, []).append((name, qty))
    inner = [(policy, RawCbor(enc_map(names))) for policy, names in policies.items()]
    return head(4, 2) + enc(coin) + enc_map(inner)


def plutus_deposit_datum(account, refund, key_hash):
    """#6.121([account, refund_address, refund_key_hash]) in definite form."""
    return bytes([0xd8, 121]) + enc([account, refund, key_hash])


def read_plutus_deposit(data):
    """Independent reader of DepositDatumV1: constructor 0 (tag 121) with three byte strings.

    Accepts a definite or indefinite field list and definite or chunked byte strings with
    shortest-form heads; rejects everything else, including trailing bytes."""
    pos = 0

    def byte():
        nonlocal pos
        if pos >= len(data):
            raise ValueError("truncated")
        pos += 1
        return data[pos - 1]

    def definite(h, limit):
        nonlocal pos
        if h >> 5 != 2:
            raise ValueError("not bytes")
        info = h & 0x1F
        if info < 24:
            n = info
        elif info == 24:
            n = byte()
            if n < 24:
                raise ValueError("non-shortest")
        else:
            raise ValueError("too long")
        if n > limit or pos + n > len(data):
            raise ValueError("length")
        pos += n
        return data[pos - n:pos]

    def bstr(limit):
        h = byte()
        if h != 0x5F:
            return definite(h, limit)
        out = b""
        while True:
            h = byte()
            if h == 0xFF:
                return out
            out += definite(h, limit - len(out))

    if byte() != 0xD8 or byte() != 121:
        raise ValueError("tag")
    lst = byte()
    if lst not in (0x83, 0x9F):
        raise ValueError("arity")
    fields = (bstr(28), bstr(64), bstr(28))
    if lst == 0x9F and byte() != 0xFF:
        raise ValueError("arity")
    if pos != len(data):
        raise ValueError("trailing")
    if len(fields[0]) != 28 or not 1 <= len(fields[1]) <= 64 or len(fields[2]) != 28:
        raise ValueError("field size")
    return fields


def compute_deposit(golden):
    out = {}
    refund = bytes.fromhex("60") + KEY_HASH
    datum = plutus_deposit_datum(ACCOUNT, refund, KEY_HASH)
    out["datum.deposit"] = datum.hex()
    indefinite = (bytes.fromhex("d8799f5f4e") + ACCOUNT[:14] + bytes.fromhex("4e") + ACCOUNT[14:]
                  + bytes.fromhex("ff581d") + refund + bytes.fromhex("581c") + KEY_HASH + bytes.fromhex("ff"))
    assert read_plutus_deposit(indefinite) == read_plutus_deposit(datum) == (ACCOUNT, refund, KEY_HASH)
    out["datum.deposit-indefinite"] = indefinite.hex()
    out["datum.floor-top-up"] = bytes([0xd8, 123, 0x80]).hex()

    out["value.ada-only"] = cardano_value(2_000_000, []).hex()
    multi = [(POLICY, b"USDM", 49_504_950), (POLICY, b"\xff", 1), (POLICY_B, b"", 7)]
    multi_cbor = cardano_value(1_500_000, multi)
    out["value.multi"] = multi_cbor.hex()
    multi_hash = hashlib.blake2b(multi_cbor, digest_size=32).digest()
    out["value.multi.hash"] = multi_hash.hex()
    single_hash = hashlib.blake2b(cardano_value(1_500_000, [(POLICY, b"USDM", 49_504_950)]),
                                  digest_size=32).digest()

    usdm_vault = bytes.fromhex(golden["id.vault.usdm"])

    def deposit_id(index):
        return b2b("yano-asset-gateway-deposit-v1\0", [usdm_vault, TX, index])

    def claim(index, shape, beneficiary, others, value_hash):
        return enc([1, deposit_id(index), usdm_vault, TX, index, 4_242_424, BLOCK, shape, beneficiary,
                    49_504_950, 1_500_000, others, value_hash]).hex()

    out["claim.deposit"] = claim(3, 0, [0, ACCOUNT], 0, single_hash)
    out["claim.malformed"] = claim(4, 0, [1, 1], 0, single_hash)
    out["claim.continuation"] = claim(0, 1, [2], 2, multi_hash)
    assert deposit_id(3).hex() == golden["id.deposit"], "deposit id agrees with the M1 vector"

    def record(status, reason, others, value_hash, credited, credited_lovelace):
        return enc([1, deposit_id(3), usdm_vault, TX, 3, 4_242_424, 77, 0, status, reason, ACCOUNT,
                    49_504_950, 1_500_000, others, value_hash, credited, credited_lovelace]).hex()

    out["record.credited"] = record(0, 0, 0, single_hash, 49_504_950, 1_500_000)
    out["record.uncredited"] = record(1, 7, 2, multi_hash, 0, 0)
    return out


def read_properties(path):
    values = {}
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            key, _, val = line.partition("=")
            values[key] = val
    return values


def check_deposit(golden_path, golden):
    path = golden_path.replace("golden-vectors.properties", "deposit-vectors.properties")
    committed = read_properties(path)
    expected = compute_deposit(golden)
    failures = [k for k in sorted(set(expected) | set(committed)) if expected.get(k) != committed.get(k)]
    for key in failures:
        print(f"MISMATCH {key}: committed={committed.get(key)} independent={expected.get(key)}")
    if failures:
        sys.exit(1)
    print(f"ADR-059 deposit vectors verified independently: {len(expected)} values")
    negative = read_properties(golden_path.replace("golden-vectors.properties",
                                                   "deposit-datum-negative-vectors.properties"))
    for name, hexval in negative.items():
        try:
            read_plutus_deposit(bytes.fromhex(hexval))
        except ValueError:
            continue
        print(f"NEGATIVE DATUM ACCEPTED independently: {name}")
        sys.exit(1)
    print(f"ADR-059 negative deposit datums rejected independently: {len(negative)}")


def compute_open():
    """ADR-065 OV1 vectors, from the documented formulas only."""
    out = {}
    domain = b2b("yano-asset-gateway-domain-v1\0",
                 [0, 1, "payments-1", GENESIS, "asset-payments", "anchored-claim-vault-v1", 1])
    usdm = asset(POLICY, b"USDM")
    open_id = b2b("yano-asset-gateway-open-vault-v1\0", [domain])
    lane = b2b("yano-asset-gateway-vault-v1\0", [domain, usdm, 1])
    dedicated = b2b("yano-asset-gateway-vault-v1\0", [domain, usdm, 0])
    assert lane != dedicated and open_id not in (lane, dedicated), "I50: lane, vault and open ids are distinct"
    out["id.open-vault"] = open_id.hex()
    out["id.lane.usdm"] = lane.hex()
    out["id.lane.ff"] = b2b("yano-asset-gateway-vault-v1\0", [domain, asset(POLICY, b"\xff"), 1]).hex()
    # LaneContinuationV1 = Constr 4 (tag 125) [lane, [ids]]; LaneTopUpV1 = Constr 5 (tag 126) [lane].
    out["datum.lane-continuation"] = (bytes([0xd8, 125]) + enc([lane, [TX]])).hex()
    out["datum.lane-continuation-empty"] = (bytes([0xd8, 125]) + enc([lane, []])).hex()
    out["datum.lane-top-up"] = (bytes([0xd8, 126]) + enc([lane])).hex()

    refund = bytes.fromhex("60") + KEY_HASH
    single = hashlib.blake2b(cardano_value(1_500_000, [(POLICY, b"USDM", 49_504_950)]), digest_size=32).digest()
    held = b2b("yano-asset-gateway-deposit-v1\0", [lane, TX, 2])
    out["id.deposit.lane"] = held.hex()
    who = [0, ACCOUNT, refund, KEY_HASH]
    out["claim.open-deposit"] = enc([1, held, lane, TX, 2, 4_242_424, BLOCK, 0, usdm, b"", who,
                                     49_504_950, 1_500_000, 1, single]).hex()
    top_up = b2b("yano-asset-gateway-deposit-v1\0", [lane, TX, 5])
    floor_hash = hashlib.blake2b(cardano_value(3_000_000, []), digest_size=32).digest()
    out["claim.open-top-up"] = enc([1, top_up, lane, TX, 5, 4_242_424, BLOCK, 6, [], lane, [2],
                                    0, 3_000_000, 0, floor_hash]).hex()
    ada_only = b2b("yano-asset-gateway-deposit-v1\0", [open_id, TX, 6])
    two_hash = hashlib.blake2b(cardano_value(2_000_000, []), digest_size=32).digest()
    out["claim.open-lovelace"] = enc([1, ada_only, open_id, TX, 6, 4_242_424, BLOCK, 0, [], b"", who,
                                      0, 2_000_000, 0, two_hash]).hex()

    def record(height, status, reason, credited, credited_lovelace):
        return enc([1, held, lane, TX, 2, 4_242_424, height, 0, status, reason, ACCOUNT, 49_504_950, 1_500_000,
                    0, single, credited, credited_lovelace]).hex()

    out["record.held"] = record(77, 1, 16, 0, 0)            # UNCREDITED(PENDING_LISTING)
    out["record.claimed"] = record(99, 0, 0, 49_504_950, 1_500_000)  # CREDITED at the claim height
    out["record.released"] = record(101, 1, 17, 0, 0)      # UNCREDITED(RELEASED) at the release height

    recipient = bytes.fromhex("61") + KEY_HASH
    out["claim.open-payout"] = enc([1, 2, domain, lane, TX, 4_242_424, BLOCK, 3, 1, 0, [TX],
                                    [[recipient, 40, 1_200_000]], [2, 60, 2_000_000, 0, single]]).hex()
    nullifier = hashlib.blake2b(b"escape\0" + lane + KEY_HASH, digest_size=32).digest()
    out["claim.open-balance-exit"] = enc([1, 3, domain, lane, TX, 4_242_424, BLOCK, 3, 1, nullifier, KEY_HASH,
                                          [recipient, 40, 1_200_000], [2, 60, 2_000_000, 0, single]]).hex()
    # The open sweep's 14th field: blake2b-256 of the canonical asset_value of output 0's native assets.
    swept = hashlib.blake2b(enc(value([(POLICY, b"USDM", 2), (POLICY, b"\xff", 1)])), digest_size=32).digest()
    out["value.swept-assets.hash"] = swept.hex()
    out["claim.open-sweep"] = enc([1, 2, domain, open_id, TX, 4_242_424, BLOCK, 4, 1, 1, [TX],
                                   [[recipient, 0, 3_000_000]], [], swept]).hex()
    out["claim.exit-mode"] = enc([1, TX, 0, 4_242_424, BLOCK, bytes.fromhex("aa" * 32), 1_234,
                                  1_764_000_000_000]).hex()
    return out


def compute_ledger():
    """ADR-065 OV1 asset-payments ledger vectors: ASSET_REGISTER, the deposit-action body, the open-vault records."""
    def ident(byte):
        return bytes([byte]) * 32

    newt = [bytes.fromhex("e1" * 28), b"NEWT"]
    out = {}
    out["governance.asset-register"] = enc([1, 4, [6, newt, "NEWT", 6]]).hex()
    out["body.deposit-ref"] = enc([ident(0x33)]).hex()
    out["record.lanes"] = enc([ident(0x41), ident(0x42)]).hex()
    out["record.held"] = enc([[ident(0x51), ident(0x41), newt]]).hex()
    # [[cursor_id / h'', cursor_shard], entries strictly ascending by id]
    out["record.active-queues"] = enc([[ident(0x61), 2], [[ident(0x41), 0x8000], [ident(0x61), 0x0005]]]).hex()
    out["record.active-queues-start"] = enc([[b"", 0], [[ident(0x41), 1 << 15], [ident(0x61), 1]]]).hex()
    out["record.open-vault-gate"] = enc([1, ident(0x71), ident(0x72), 5, b""]).hex()
    out["record.open-vault-gate-open"] = enc([1, ident(0x71), ident(0x72), 5, ident(0x73)]).hex()
    out["record.exit-mode"] = enc([1, ident(0x81), ident(0x82), 7, 8, 9]).hex()
    # ADR-059 M4a ap/forced/<RequestId>: [1, outcome, id / h'', reason, height]; outcome 0 RESERVED, 1 REJECTED,
    # 2 RELEASED; reason 4 = NOT_OWNER.
    out["record.forced-reserved"] = enc([1, 0, ident(0x91), 0, 12]).hex()
    out["record.forced-rejected"] = enc([1, 1, b"", 4, 13]).hex()
    out["record.forced-released"] = enc([1, 2, ident(0x92), 0, 14]).hex()
    return out


def check_ledger(path):
    committed = read_properties(path)
    expected = compute_ledger()
    failures = [k for k in sorted(set(expected) | set(committed)) if expected.get(k) != committed.get(k)]
    for key in failures:
        print(f"MISMATCH {key}: committed={committed.get(key)} independent={expected.get(key)}")
    if failures:
        sys.exit(1)
    print(f"ADR-065 asset-payments ledger vectors verified independently: {len(expected)} values")


def check_open(golden_path):
    path = golden_path.replace("golden-vectors.properties", "open-vault-vectors.properties")
    committed = read_properties(path)
    expected = compute_open()
    failures = [k for k in sorted(set(expected) | set(committed)) if expected.get(k) != committed.get(k)]
    for key in failures:
        print(f"MISMATCH {key}: committed={committed.get(key)} independent={expected.get(key)}")
    if failures:
        sys.exit(1)
    print(f"ADR-065 open-vault vectors verified independently: {len(expected)} values")


def compute_forced():
    """ADR-059 M4a forced-withdrawal vectors, from the documented formulas only."""
    out = {}
    domain = b2b("yano-asset-gateway-domain-v1\0",
                 [0, 1, "payments-1", GENESIS, "asset-payments", "anchored-claim-vault-v1", 1])
    vault = b2b("yano-asset-gateway-vault-v1\0", [domain, asset(POLICY, b"USDM"), 0])
    # requestId = blake2b-256("forced\0" || CBOR [tx_id, index]) of the first spent input (D8g R1).
    request_id = hashlib.blake2b(b"forced\0" + enc([TX, 3]), digest_size=32).digest()
    out["id.forced-request"] = request_id.hex()
    recipient = bytes.fromhex("61") + KEY_HASH
    posted = 1_764_000_000_000

    def plutus_datum(amount):
        # Constr 0 (tag 121), indefinite field list; amount Constr 0 [int] or Constr 1 [] (tag 122).
        amount_data = (bytes([0xd8, 121, 0x9f]) + enc(amount) + b"\xff") if amount else bytes([0xd8, 122, 0x80])
        return (bytes([0xd8, 121, 0x9f]) + enc(ACCOUNT) + enc(vault) + amount_data + enc(recipient)
                + enc(KEY_HASH) + enc(posted) + b"\xff")

    out["datum.forced-exact"] = plutus_datum(40).hex()
    out["datum.forced-all"] = plutus_datum(None).hex()

    def claim(kind, ordinal, request):
        return enc([1, kind, domain, TX, ordinal, 4_242_424, BLOCK, request_id, request]).hex()

    out["claim.forced-request"] = claim(0, 0, [ACCOUNT, vault, 40, recipient, KEY_HASH, posted])
    out["claim.forced-request-all"] = claim(0, 0, [ACCOUNT, vault, 0, recipient, KEY_HASH, posted])
    out["claim.forced-malformed"] = claim(0, 1, [])
    out["claim.forced-burn"] = claim(1, 2, [])
    return out


def check_forced(golden_path):
    path = golden_path.replace("golden-vectors.properties", "forced-vectors.properties")
    committed = read_properties(path)
    expected = compute_forced()
    failures = [k for k in sorted(set(expected) | set(committed)) if expected.get(k) != committed.get(k)]
    for key in failures:
        print(f"MISMATCH {key}: committed={committed.get(key)} independent={expected.get(key)}")
    if failures:
        sys.exit(1)
    print(f"ADR-059 forced-withdrawal vectors verified independently: {len(expected)} values")


def decode(data):
    """Minimal decoder for the contract subset; raises ValueError on anything outside it."""
    pos = 0

    def arg(info):
        nonlocal pos
        if info < 24:
            return info
        size = {24: 1, 25: 2, 26: 4, 27: 8}.get(info)
        if size is None or pos + size > len(data):
            raise ValueError("bad head")
        value = int.from_bytes(data[pos:pos + size], "big")
        pos += size
        return value

    def item(depth):
        nonlocal pos
        if depth > 8 or pos >= len(data):
            raise ValueError("depth or truncation")
        initial = data[pos]
        pos += 1
        major, info = initial >> 5, initial & 0x1F
        if major == 0:
            return arg(info)
        if major in (2, 3):
            n = arg(info)
            if pos + n > len(data):
                raise ValueError("truncated")
            raw = data[pos:pos + n]
            pos += n
            return raw if major == 2 else raw.decode("utf-8")
        if major == 4:
            return [item(depth + 1) for _ in range(arg(info))]
        raise ValueError("outside the contract subset")

    obj = item(1)
    if pos != len(data):
        raise ValueError("trailing bytes")
    return obj


def valid_asset_value(data):
    """Independent re-statement of the AssetValue rules (ADR-059 D3)."""
    try:
        obj = decode(data)
    except ValueError:
        return False
    if not isinstance(obj, list) or len(obj) > 16:
        return False
    previous = None
    for entry in obj:
        if not isinstance(entry, list) or len(entry) != 3:
            return False
        policy, name, qty = entry
        if not isinstance(policy, bytes) or not isinstance(name, bytes) or not isinstance(qty, int):
            return False
        if isinstance(qty, bool) or qty < 1 or qty > MAX_U64:
            return False
        if len(policy) not in (0, 28) or len(name) > 32 or (len(policy) == 0 and len(name) != 0):
            return False
        key = enc([policy, name])
        if previous is not None and previous >= key:
            return False
        previous = key
    return enc(obj) == data  # canonical: re-encoding must reproduce the input exactly


def check_negative(path):
    count = 0
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            name, _, hexval = line.partition("=")
            if valid_asset_value(bytes.fromhex(hexval)):
                print(f"NEGATIVE VECTOR ACCEPTED independently: {name}")
                sys.exit(1)
            count += 1
    print(f"ADR-059 negative vectors rejected independently: {count}")


def main(path):
    committed = {}
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            key, _, val = line.partition("=")
            committed[key] = val
    expected = compute()
    failures = [k for k in sorted(set(expected) | set(committed))
                if expected.get(k) != committed.get(k)]
    for key in failures:
        print(f"MISMATCH {key}: committed={committed.get(key)} independent={expected.get(key)}")
    if failures:
        sys.exit(1)
    oracle = "with cbor2 cross-check" if cbor2 is not None else "stdlib only; cbor2 not installed"
    print(f"ADR-059 golden vectors verified independently ({oracle}): {len(expected)} values")
    check_negative(path.replace("golden-vectors.properties", "negative-vectors.properties"))
    check_deposit(path, committed)
    check_open(path)
    check_forced(path)


def check_derivation(path):
    """ADR-072 T1: the ids of each derivation vector (GatewayDomain, VaultId, OpenVaultId) from its own inputs.

    Each vector <p> lists its inputs (<p>.network-id, .network-magic, .chain-id, .genesis-id, .vault.N.asset as
    lovelace or <policy hex>.<name hex>, and .open-vault.vault-id when it has an open vault) beside the values the
    derivation produced; the ids are recomputed here and compared, the scripts are checked by julc in the Java test.
    """
    committed = read_properties(path)
    names = sorted({key.split(".", 1)[0] for key in committed})
    checked = 0
    failures = []
    for name in names:
        def get(field):
            return committed[name + "." + field]
        domain = b2b("yano-asset-gateway-domain-v1\0",
                     [int(get("network-id")), int(get("network-magic")), get("chain-id"),
                      bytes.fromhex(get("genesis-id")), "asset-payments", "anchored-claim-vault-v1", 1])
        expected = {name + ".domain-id": domain.hex()}
        index = 0
        while name + ".vault." + str(index) + ".asset" in committed:
            unit = get("vault." + str(index) + ".asset")
            if unit == "lovelace":
                vault_asset = asset(b"", b"")
            else:
                policy, _, asset_name = unit.partition(".")
                vault_asset = asset(bytes.fromhex(policy), bytes.fromhex(asset_name))
            expected[name + ".vault." + str(index) + ".vault-id"] = b2b(
                "yano-asset-gateway-vault-v1\0", [domain, vault_asset, 0]).hex()
            index += 1
        if name + ".open-vault.vault-id" in committed:
            expected[name + ".open-vault.vault-id"] = b2b("yano-asset-gateway-open-vault-v1\0", [domain]).hex()
        for key, value in expected.items():
            if committed.get(key) != value:
                failures.append(f"MISMATCH {key}: committed={committed.get(key)} independent={value}")
            checked += 1
    for failure in failures:
        print(failure)
    if failures or checked == 0:
        sys.exit(1)
    print(f"ADR-072 derivation ids verified independently: {checked} values in {len(names)} vectors")


if __name__ == "__main__":
    main(sys.argv[1])
    if len(sys.argv) == 4 and sys.argv[2] == "--ledger":
        check_ledger(sys.argv[3])
    if len(sys.argv) == 4 and sys.argv[2] == "--derivation":
        check_derivation(sys.argv[3])
