#!/usr/bin/env python3
"""Independent finality-certificate vectors for app-block v3 (ADR-068 D5, D6; test T2).

Built from framework/api/src/main/cddl/appchain/app-block.cddl with a separate CBOR library
(cbor2, canonical mode) and a separate Ed25519 implementation (PyNaCl / libsodium), never from
the Java code under test.

    python3 -m venv .venv && .venv/bin/pip install cbor2 pynacl
    .venv/bin/python scripts/appchain/generate_finality_cert_vectors.py \
        > framework/api/src/test/resources/appchain/finality-cert/v1/vectors.json
"""
import hashlib
import json
import struct

import cbor2
import nacl.signing

COMMIT_DOMAIN = b"yano-appchain-commit-v2\x00"


def enc(value):
    return cbor2.dumps(value, canonical=True)


def h(data):
    return hashlib.blake2b(data, digest_size=32).digest()


def filled(byte):
    return bytes([byte]) * 32


SIGNERS = [nacl.signing.SigningKey(filled(seed)) for seed in (1, 2, 3)]


def header_fields(block):
    return [3, block["chainId"], block["height"], block["context"], block["view"], block["prevHash"],
            block["l1Slot"], block["l1BlockHash"], block["timestamp"], block["messagesRoot"],
            block["stateRoot"]]


def block_hash(block):
    return h(enc(header_fields(block) + [block["proposer"], h(block["justification"])]))


def value_hash(block):
    return h(enc([3, block["chainId"], block["height"], block["context"], block["prevHash"],
                  block["l1Slot"], block["l1BlockHash"], block["timestamp"], block["messagesRoot"],
                  block["stateRoot"]]))


def commit_digest(block, view):
    return h(COMMIT_DOMAIN + struct.pack(">QQ", block["height"], view) + block["context"]
             + block_hash(block) + value_hash(block))


def cert_items(scheme, view, signatures):
    return [scheme, view, signatures] if scheme == 1 else [scheme, signatures]


def full_block(block, cert):
    return enc(header_fields(block) + [[], block["proposer"], block["justification"], cert])


def block_json(block):
    return {key: value.hex() if isinstance(value, bytes) else value for key, value in block.items()}


ORIGIN_VIEW_0 = {
    "chainId": "finality-cert-vectors", "height": 7, "context": filled(0x11), "view": 0,
    "prevHash": filled(0x22), "l1Slot": 42, "l1BlockHash": filled(0x33), "timestamp": 1_765_000_000_000,
    "messagesRoot": bytes(32), "stateRoot": filled(0x44), "proposer": bytes(SIGNERS[0].verify_key),
    "justification": b"",
}
ORIGIN_VIEW_2 = dict(ORIGIN_VIEW_0, height=8, view=2, prevHash=filled(0x55), l1Slot=0, l1BlockHash=b"",
                     proposer=bytes(SIGNERS[1].verify_key), justification=bytes(range(40)))

valid = []
invalid = []


def add_valid(name, block, certifying_view, signer_count=2):
    scheme = 0 if certifying_view == block["view"] else 1
    digest = commit_digest(block, certifying_view)
    signatures = sorted(([bytes(key.verify_key), key.sign(digest).signature]
                         for key in SIGNERS[:signer_count]), key=lambda pair: pair[0])
    cert = cert_items(scheme, certifying_view, signatures)
    valid.append({
        "name": name,
        "block": block_json(block),
        "blockHash": block_hash(block).hex(),
        "valueHash": value_hash(block).hex(),
        "scheme": scheme,
        "certifyingView": certifying_view,
        "commitDigest": digest.hex(),
        "signatures": [{"signer": signer.hex(), "signature": signature.hex()} for signer, signature in signatures],
        "certHex": enc(cert).hex(),
        "blockHex": full_block(block, cert).hex(),
    })


def add_invalid_cert(name, raw, reason):
    invalid.append({"name": name, "kind": "cert", "hex": raw.hex(), "invalid": reason})


def add_invalid_block(name, block, raw_cert, reason):
    invalid.append({"name": name, "kind": "block", "hex": full_block(block, raw_cert).hex(),
                    "invalid": reason})


add_valid("scheme0-origin-view-0", ORIGIN_VIEW_0, 0)
add_valid("scheme1-origin-view-0-certified-view-1", ORIGIN_VIEW_0, 1)
add_valid("scheme0-origin-view-2", ORIGIN_VIEW_2, 2, signer_count=3)
add_valid("scheme1-origin-view-2-certified-view-5", ORIGIN_VIEW_2, 5, signer_count=3)
add_valid("scheme1-origin-view-2-certified-view-2^32", ORIGIN_VIEW_2, 1 << 32)

SIG = [[bytes(SIGNERS[0].verify_key), bytes(64)]]
add_invalid_cert("scheme1-view-0", enc([1, 0, SIG]), "scheme 1 with view 0 never exceeds a header view")
add_invalid_cert("scheme1-without-view", enc([1, SIG]), "scheme 1 lacks its view")
add_invalid_cert("scheme0-with-view", enc([0, 1, SIG]), "scheme 0 carries no view")
add_invalid_cert("scheme0-extra-item", enc([0, SIG, 0]), "extra item")
add_invalid_cert("scheme1-extra-item", enc([1, 3, SIG, 0]), "extra item")
add_invalid_cert("scheme1-non-shortest-view", bytes([0x83, 0x01, 0x18, 0x01]) + enc(SIG),
                 "view 1 encoded in two bytes")
add_invalid_cert("scheme1-indefinite-array", bytes([0x9f, 0x01, 0x03]) + enc(SIG) + bytes([0xff]),
                 "indefinite-length certificate")
add_invalid_block("scheme1-view-equals-header-view-0", ORIGIN_VIEW_0, [1, 0, SIG],
                  "scheme 1 whose view equals the header view")
add_invalid_block("scheme1-view-equals-header-view-2", ORIGIN_VIEW_2, [1, 2, SIG],
                  "scheme 1 whose view equals the header view")
add_invalid_block("scheme1-view-below-header-view", ORIGIN_VIEW_2, [1, 1, SIG],
                  "scheme 1 whose view is below the header view")
add_invalid_block("scheme1-extra-item-in-block", ORIGIN_VIEW_0, [1, 1, SIG, 0], "extra certificate item")

# Scheme 1 has one signature order: ascending unsigned signer bytes. Scheme 0 keeps collection order.
SORTED = sorted([[bytes(key.verify_key), bytes(64)] for key in SIGNERS[:2]], key=lambda pair: pair[0])
add_invalid_cert("scheme1-descending-signers", enc([1, 1, SORTED[::-1]]), "scheme-1 signers out of order")
add_invalid_block("scheme1-descending-signers-in-block", ORIGIN_VIEW_0, [1, 1, SORTED[::-1]],
                  "scheme-1 signers out of order")
add_invalid_cert("scheme2", enc([2, SIG]), "scheme 2 is not defined")
add_invalid_cert("scheme7", enc([7, SIG]), "scheme 7 is not defined")
add_invalid_block("scheme2-in-block", ORIGIN_VIEW_0, [2, SIG], "scheme 2 is not defined")

# Scheme 1 has no duplicate signers; every scheme has 32-byte signers, 64-byte signatures and at most
# 32 signatures (the v1 membership bound).
DUPLICATE = [[bytes(SIGNERS[0].verify_key), bytes(64)]] * 2
add_invalid_cert("scheme1-duplicate-signers", enc([1, 1, DUPLICATE]), "duplicate scheme-1 signer")
add_invalid_block("scheme1-duplicate-signers-in-block", ORIGIN_VIEW_0, [1, 1, DUPLICATE],
                  "duplicate scheme-1 signer")
add_invalid_cert("scheme1-empty-signer-and-signature", bytes.fromhex("83010181824040"),
                 "empty signer and signature")
add_invalid_cert("scheme0-short-signer", enc([0, [[bytes(31), bytes(64)]]]), "31-byte signer")
add_invalid_cert("scheme0-short-signature", enc([0, [[bytes(32), bytes(63)]]]), "63-byte signature")
add_invalid_cert("scheme1-long-signature", enc([1, 1, [[bytes(32), bytes(65)]]]), "65-byte signature")
add_invalid_block("scheme1-short-signer-in-block", ORIGIN_VIEW_0, [1, 1, [[bytes(31), bytes(64)]]],
                  "31-byte signer")
THIRTY_THREE = [[bytes([index]) * 32, bytes(64)] for index in range(1, 34)]
add_invalid_cert("scheme0-33-signatures", enc([0, THIRTY_THREE]), "more signatures than members")
add_invalid_cert("scheme1-33-signatures", enc([1, 1, THIRTY_THREE]), "more signatures than members")
add_invalid_block("scheme1-33-signatures-in-block", ORIGIN_VIEW_0, [1, 1, THIRTY_THREE],
                  "more signatures than members")

# Wrongly typed items are refused explicitly.
add_invalid_cert("scheme1-text-view", enc([1, "1", SIG]), "view is not an unsigned integer")
add_invalid_cert("scheme0-map-signatures", enc([0, {}]), "signatures are not an array")
add_invalid_cert("scheme0-signature-not-a-pair", enc([0, [bytes(96)]]), "signature entry is not a pair")
add_invalid_cert("text-scheme", enc(["0", SIG]), "scheme is not an unsigned integer")

print(json.dumps({"commitDomain": COMMIT_DOMAIN.hex(), "valid": valid, "invalid": invalid}, indent=2))
