#!/usr/bin/env python3
"""ADR-071 T2/T4: independent vectors for the per-block entry.

Built with Python's hashlib.blake2b and a hand-written CBOR encoder only; it imports nothing from the code under test.
Run from this directory:

    python3 -I entry_vectors.py > entry-vectors-v1.json

The Java encoder (FinalizedBlockMessageRootIndexVectorsTest) and the julc verifier
(BlockMessageRootOnChainVectorsTest) must reproduce every byte.
"""
import hashlib
import json
import struct

KEY_PREFIX = b"~yano/finalized-block-messages/v1/block/"
LIST_DOMAIN = b"yano:ox:list-root:v1"


def blake(data):
    return hashlib.blake2b(data, digest_size=32).digest()


def head(major, value):
    if value < 24:
        return bytes([(major << 5) | value])
    if value < 1 << 8:
        return bytes([(major << 5) | 24, value])
    if value < 1 << 16:
        return bytes([(major << 5) | 25]) + struct.pack(">H", value)
    if value < 1 << 32:
        return bytes([(major << 5) | 26]) + struct.pack(">I", value)
    return bytes([(major << 5) | 27]) + struct.pack(">Q", value)


def uint(value):
    return head(0, value)


def bstr(value):
    return head(2, len(value)) + value


def tstr(value):
    data = value.encode("utf-8")
    return head(3, len(data)) + data


def array(items):
    return head(4, len(items)) + b"".join(items)


def entry_key(height):
    return KEY_PREFIX + struct.pack(">Q", height)


def messages_root(ids):
    """The header's message tree: pairs hashed left || right, an odd level duplicates its last node."""
    if not ids:
        return bytes(32)
    level = list(ids)
    while len(level) > 1:
        if len(level) % 2:
            level.append(level[-1])
        level = [blake(level[i] + level[i + 1]) for i in range(0, len(level), 2)]
    return level[0]


def message_path(ids, index):
    level = list(ids)
    path = []
    while len(level) > 1:
        if len(level) % 2:
            level.append(level[-1])
        path.append(level[index ^ 1])
        level = [blake(level[i] + level[i + 1]) for i in range(0, len(level), 2)]
        index //= 2
    return path


def outcomes_root(hashes):
    """The outcome list commitment: an odd node passes through, the root binds the domain and the count."""
    if not hashes:
        return bytes(32)
    level = list(hashes)
    while len(level) > 1:
        nxt = [blake(level[i] + level[i + 1]) for i in range(0, len(level) - 1, 2)]
        if len(level) % 2:
            nxt.append(level[-1])
        level = nxt
    return blake(LIST_DOMAIN + struct.pack(">I", len(hashes)) + level[0])


def outcome_record(height, ordinal, source, lookup_key, body):
    return array([uint(height), uint(ordinal), tstr(source), bstr(lookup_key), bstr(body)])


def single_leaf_mpf_root(key, value):
    """An MPF holding one leaf: blake2b(0xff || blake2b(key) || blake2b(value)) (the whole path is the suffix)."""
    return blake(b"\xff" + blake(key) + blake(value))


def vector(name, height, message_count, outcome_count):
    ids = [blake(b"adr071-message-%d-%d" % (height, i)) for i in range(message_count)]
    records = [outcome_record(height, i, "payments", blake(b"lookup-%d" % i), b"receipt-%d" % i)
               for i in range(outcome_count)]
    hashes = [blake(record) for record in records]
    timestamp = 1_700_000_000_000 + height * 1_000
    parent = blake(b"adr071-parent-state-root-%d" % height)
    m_root = messages_root(ids)
    o_root = outcomes_root(hashes)
    value = array([uint(1), bstr(m_root), uint(message_count), bstr(o_root), uint(outcome_count), uint(timestamp),
                   bstr(parent)])
    index = message_count - 1
    key = entry_key(height)
    return {
        "name": name,
        "height": height,
        "messageIds": [m.hex() for m in ids] if message_count <= 16 else None,
        "messageIdSeed": "blake2b-256('adr071-message-<height>-<i>')",
        "messageCount": message_count,
        "messagesRoot": m_root.hex(),
        "outcomeRecords": [r.hex() for r in records],
        "outcomeCount": outcome_count,
        "outcomesRoot": o_root.hex(),
        "timestampMs": timestamp,
        "parentStateRoot": parent.hex(),
        "entryKey": key.hex(),
        "entry": value.hex(),
        "provenIndex": index,
        "provenMessageId": ids[index].hex(),
        "provenSiblings": [s.hex() for s in message_path(ids, index)],
        "singleLeafStateRoot": single_leaf_mpf_root(key, value).hex(),
    }


def main():
    vectors = []
    for messages in (1, 2, 3, 4096):
        for outcomes in (0, 3):
            vectors.append(vector("messages-%d-outcomes-%d" % (messages, outcomes), 7, messages, outcomes))
    keys = [{"height": h, "entryKey": entry_key(h).hex()} for h in (1, 2, 1 << 32, (1 << 63) - 1)]
    print(json.dumps({"schema": "adr071-entry-vectors-v1", "vectors": vectors, "keys": keys}, indent=1))


if __name__ == "__main__":
    main()
