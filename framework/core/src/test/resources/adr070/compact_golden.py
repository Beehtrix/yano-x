#!/usr/bin/env python3
"""ADR-070 T2: independent expected bytes for compact proposals.

Builds deterministic blocks with cbor2 and hashlib.blake2b only (no Yano code) and writes, per case, the inputs
(header fields, message fields, the inline indices and the pool subsets) and the expected outputs: every message
id, the messages root, the canonical full block, the compact proposal and the auth digest. The Java test
CompactProposalGoldenTest rebuilds from the inputs and compares byte for byte.

Usage: python3 compact_golden.py > compact_golden.json
"""
import hashlib
import json
import random

import cbor2


def b2b(data):
    return hashlib.blake2b(data, digest_size=32).digest()


def message(chain, topic, sender, seq, expires, body, signature):
    signed = cbor2.dumps([chain, topic, sender, seq, expires, body])
    mid = b2b(signed)
    return {"version": 2, "id": mid, "chain": chain, "topic": topic, "sender": sender, "seq": seq,
            "expires": expires, "body": body, "scheme": 0, "proof": signature}


def message_item(m):
    return [m["version"], m["id"], m["chain"], m["topic"], m["sender"], m["seq"], m["expires"], m["body"],
            [m["scheme"], m["proof"]]]


def merkle(ids):
    if not ids:
        return bytes(32)
    level = list(ids)
    while len(level) > 1:
        nxt = []
        for i in range(0, len(level), 2):
            left = level[i]
            right = level[i + 1] if i + 1 < len(level) else left
            nxt.append(b2b(left + right))
        level = nxt
    return level[0]


def case(rng, name, count, topics):
    chain = "compact-golden"
    sender_keys = [bytes([fill]) * 32 for fill in (91, 92, 93)]
    messages = []
    for index in range(count):
        topic = topics[index % len(topics)]
        body = bytes(rng.getrandbits(8) for _ in range(rng.randint(1, 300)))
        sig = bytes(rng.getrandbits(8) for _ in range(64))
        messages.append(message(chain, topic, sender_keys[index % 3], 1000 + index, 4_000_000_000, body, sig))
    ids = [m["id"] for m in messages]
    header = {"version": 3, "chain": chain, "height": 7 + count, "context": bytes(range(32)), "view": count % 3,
              "prev": bytes([count % 256]) * 32, "l1Slot": 0 if count % 2 else 12345,
              "l1Hash": b"" if count % 2 else bytes([7]) * 32, "timestamp": 1_765_000_000_000 + count,
              "messagesRoot": merkle(ids), "stateRoot": bytes([count % 251]) * 32,
              "proposer": sender_keys[0], "justification": b"" if count % 3 == 0 else bytes([1, 2, 3])}
    head = [header["version"], header["chain"], header["height"], header["context"], header["view"],
            header["prev"], header["l1Slot"], header["l1Hash"], header["timestamp"], header["messagesRoot"],
            header["stateRoot"]]
    full = cbor2.dumps(head + [[message_item(m) for m in messages], header["proposer"], header["justification"],
                               [0, []]])
    sizes = [len(cbor2.dumps(message_item(m))) for m in messages]
    auth = b2b(cbor2.dumps([[m["scheme"], m["proof"]] for m in messages]))
    inline = sorted(rng.sample(range(count), k=min(count, rng.randint(0, 3)))) if count else []
    compact = cbor2.dumps([1, head, header["proposer"], header["justification"], ids, sizes, auth,
                           [[i, message_item(messages[i])] for i in inline]])
    pool = sorted(rng.sample(range(count), k=rng.randint(0, count))) if count else []
    hexed = lambda value: value.hex() if isinstance(value, bytes) else value
    return {
        "name": name,
        "header": {key: hexed(value) for key, value in header.items()},
        "messages": [{key: hexed(value) for key, value in m.items()} for m in messages],
        "inline": inline,
        "pool": pool,
        "expected": {"ids": [i.hex() for i in ids], "messagesRoot": header["messagesRoot"].hex(),
                     "full": full.hex(), "compact": compact.hex(), "authDigest": auth.hex(), "sizes": sizes},
    }


def main():
    rng = random.Random(70)
    cases = [
        case(rng, "one-payment", 1, ["payments"]),
        case(rng, "ordered-log-odd", 7, ["orders"]),
        case(rng, "governance-and-observations", 12,
             ["orders", "~governance/member-add", "~l1/utxo", "~observation/result"]),
        case(rng, "payments-64", 64, ["payments", "payments", "transfer"]),
    ]
    print(json.dumps({"generator": "compact_golden.py", "cases": cases}, indent=1))


if __name__ == "__main__":
    main()
