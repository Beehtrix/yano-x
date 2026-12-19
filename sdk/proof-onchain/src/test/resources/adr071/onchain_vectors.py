#!/usr/bin/env python3
"""ADR-071 M1b: independent conformance vectors for the outcome and historical-state on-chain verifiers.

Built with Python's hashlib.blake2b and a hand-written CBOR encoder only; it imports nothing from the code under test.
Run from this directory:

    python3 -I onchain_vectors.py > onchain-vectors-v1.json

The Java encoders (OutcomeRecordV1, OutcomeKeys, FinalizedBlockMessageRootIndex.BlockRecord) and the compiled julc
verifiers (BlockOutcomeOnChainVerifierTest, HistoricalStateOnChainVerifierTest) must reproduce every byte.

Outcome vectors: every ordinal of lists of 1, 2, 3, 5, 6, 7, 24 and 25 records, with heights, ordinals and body
lengths on both sides of every CBOR head boundary, plus one 16,384-byte body. Each path step is [side, sibling] with
side 0 = left, 1 = right, 2 = pass-through (empty sibling).

Historical vectors: stateRoot(H) is a one-leaf MPF holding an account key; entry(H+1) carries it as parentStateRoot;
the anchored root is a one-leaf MPF holding entry(H+1).

Entry vectors: entries at the bounds of the decoder's rules (message count at most 10,000, outcome count at most
1,048,576, a zero outcome count only with 32 zero bytes as the outcomes root), each under a one-leaf anchored root,
with "accept" saying whether every reader (Java, the payments client, the julc decoder) must decode it.
"""
import hashlib
import json
import struct

KEY_PREFIX = b"~yano/finalized-block-messages/v1/block/"
LIST_DOMAIN = b"yano:ox:list-root:v1"
LEFT, RIGHT, PASS_THROUGH = 0, 1, 2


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


def entry(messages_root, message_count, outcomes_root, outcome_count, timestamp, parent):
    return array([uint(1), bstr(messages_root), uint(message_count), bstr(outcomes_root), uint(outcome_count),
                  uint(timestamp), bstr(parent)])


def single_leaf_mpf_root(key, value):
    """An MPF holding one leaf: blake2b(0xff || blake2b(key) || blake2b(value)) (the whole path is the suffix)."""
    return blake(b"\xff" + blake(key) + blake(value))


def leaf_suffix(key):
    return b"\xff" + blake(key)


def list_root(hashes):
    """The outcome list commitment: an odd node passes through, the root binds the domain and the count."""
    level = list(hashes)
    while len(level) > 1:
        nxt = [blake(level[i] + level[i + 1]) for i in range(0, len(level) - 1, 2)]
        if len(level) % 2:
            nxt.append(level[-1])
        level = nxt
    return blake(LIST_DOMAIN + struct.pack(">I", len(hashes)) + level[0])


def list_path(hashes, index):
    level = list(hashes)
    path = []
    while len(level) > 1:
        if index % 2:
            path.append([LEFT, level[index - 1].hex()])
        elif index + 1 < len(level):
            path.append([RIGHT, level[index + 1].hex()])
        else:
            path.append([PASS_THROUGH, ""])
        nxt = [blake(level[i] + level[i + 1]) for i in range(0, len(level) - 1, 2)]
        if len(level) % 2:
            nxt.append(level[-1])
        level = nxt
        index //= 2
    return path


BODY_LENGTHS = (0, 1, 23, 24, 255, 256)
SOURCES = ("payments", "composite.event-bindings", "s" * 23, "t" * 24, "u" * 128)


def outcome_vector(height, count, big_body=False):
    records = []
    for ordinal in range(count):
        source = SOURCES[ordinal % len(SOURCES)]
        lookup = blake(b"adr071-lookup-%d-%d" % (height, ordinal))[: 1 + (ordinal * 7) % 64]
        length = 16384 if big_body else BODY_LENGTHS[ordinal % len(BODY_LENGTHS)]
        body = bytes((height + ordinal + i) % 256 for i in range(length))
        records.append((ordinal, source, lookup, body))
    encoded = [array([uint(height), uint(o), tstr(s), bstr(k), bstr(b)]) for o, s, k, b in records]
    hashes = [blake(e) for e in encoded]
    o_root = list_root(hashes)
    m_root = blake(b"adr071-messages-root-%d" % height)
    timestamp = 1_700_000_000_000 + (height % 1_000_000) * 1_000
    parent = blake(b"adr071-parent-%d" % height)
    value = entry(m_root, count, o_root, count, timestamp, parent)
    key = entry_key(height)
    return {
        "name": "height-%d-outcomes-%d%s" % (height, count, "-max-body" if big_body else ""),
        "height": height,
        "outcomeCount": count,
        "outcomesRoot": o_root.hex(),
        "entryKey": key.hex(),
        "entry": value.hex(),
        "leafSuffix": leaf_suffix(key).hex(),
        "singleLeafStateRoot": single_leaf_mpf_root(key, value).hex(),
        "records": [{
            "ordinal": o,
            "source": s,
            "lookupKey": k.hex(),
            "body": b.hex(),
            "encoded": e.hex(),
            "hash": h.hex(),
            "path": list_path(hashes, o),
        } for (o, s, k, b), e, h in zip(records, encoded, hashes)],
    }


def historical_vector(height):
    account_key = b"balances/alice"
    balance = array([uint(1), uint(1_000 + height)])
    state_root = single_leaf_mpf_root(account_key, balance)
    next_height = height + 1
    value = entry(blake(b"adr071-m-%d" % next_height), 1, bytes(32), 0,
                  1_700_000_000_000 + (next_height % 1_000_000) * 1_000, state_root)
    key = entry_key(next_height)
    return {
        "name": "balance-at-%d" % height,
        "height": height,
        "stateKey": account_key.hex(),
        "stateValue": balance.hex(),
        "stateLeafSuffix": leaf_suffix(account_key).hex(),
        "stateRootAtHeight": state_root.hex(),
        "nextEntryKey": key.hex(),
        "nextEntry": value.hex(),
        "nextEntryLeafSuffix": leaf_suffix(key).hex(),
        "anchoredRoot": single_leaf_mpf_root(key, value).hex(),
    }


def entry_vector(name, message_count, outcomes_root, outcome_count, accept):
    height = 77
    messages_root = blake(b"adr071-entry-message-%s" % name.encode())
    parent = blake(b"adr071-entry-parent-%s" % name.encode())
    value = entry(messages_root, message_count, outcomes_root, outcome_count, 1_700_000_077_000, parent)
    key = entry_key(height)
    return {
        "name": name,
        "accept": accept,
        "height": height,
        "messagesRoot": messages_root.hex(),
        "messageCount": message_count,
        "parentStateRoot": parent.hex(),
        "entryKey": key.hex(),
        "entry": value.hex(),
        "leafSuffix": leaf_suffix(key).hex(),
        "anchoredRoot": single_leaf_mpf_root(key, value).hex(),
    }


def entry_vectors():
    zero = bytes(32)
    some = blake(b"adr071-entry-outcomes-root")
    nonzero_last = bytes(31) + b"\x01"
    return [
        entry_vector("no-outcomes-zero-root", 1, zero, 0, True),
        entry_vector("no-outcomes-nonzero-root", 1, nonzero_last, 0, False),
        entry_vector("no-outcomes-random-root", 1, some, 0, False),
        entry_vector("outcomes-at-limit", 1, some, 1_048_576, True),
        entry_vector("outcomes-over-limit", 1, some, 1_048_577, False),
        entry_vector("messages-at-limit", 10_000, zero, 0, True),
        entry_vector("messages-over-limit", 10_001, zero, 0, False),
    ]


def main():
    outcomes = []
    heights = (1, 23, 24, 255, 256, 65535, 65536, 1 << 32)
    for i, count in enumerate((1, 2, 3, 5, 6, 7, 24, 25)):
        outcomes.append(outcome_vector(heights[i], count))
    outcomes.append(outcome_vector((1 << 63) - 1, 1, big_body=True))
    historical = [historical_vector(h) for h in (0, 1, 23, 255, 1 << 32, (1 << 63) - 2)]
    print(json.dumps({"schema": "adr071-onchain-vectors-v1", "outcomes": outcomes, "historical": historical,
                      "entries": entry_vectors()}, indent=1))


if __name__ == "__main__":
    main()
