# Issuer console

A web console for the issuer of a controlled asset on an `asset-payments` app
ledger (ADR-066, milestones M1 and M1b), and for its KYC verifiers. The issuer
uses it to:

- **view** each controlled vault: its powers, the issuer admin's and each role's
  M-of-N with their key hashes, the current issuer pause, the frozen accounts,
  the forced-transfer history, the issuer receipts, the KYC policy (the
  ledger's flags and the L1 token's own checks, shown apart), the known
  verifiers, and any account's freeze, hold and KYC;
- **compose** an issuer command: `FreezeAccount`, `UnfreezeAccount`,
  `ForcedTransfer`, `PauseTransfers`, `SetRole`, `RotateAdmin` or
  `SetKycPolicy`;
- **collect** its M-of-N signatures, each signer with their own CIP-30 wallet,
  in this browser or on another machine;
- **submit** it on the `asset-payments.issuer` topic and follow its issuer
  receipt.

A **verifier** uses its **Verifier** page to attest that an account passed its
KYC check, until a date, or to revoke that. Review is gated in the ledger's
order: a known verifier (all pages of the known verifiers are read), a
registered account, a `seq` greater than the stored one, then permission to
create the pair. The stored entry comes from `kyc/entries/{account}/{verifier}`,
which serves a pair whether or not an asset trusts the verifier now (so an
entry stays visible after trust is removed). `seq` is read from the entry's
proven value, as a bigint. A 404 `KYC_ENTRY_NOT_FOUND` means nothing is stored;
any other failure is a failed read, and only then is `seq` entered by hand.
Changing a signed field drops the reviewed body and its signature. Each
submission follows its own pair's entry, and is shown as recorded only when the
stored statement equals the signed one (`seq`, dates and claims hash); a later
or different one is shown as superseding it. It connects its single-key wallet
and hashes its own record of the check (free text or a file) locally. Then it
encodes the attestation with a `seq` greater than the stored one, signs it with
`signData`, checks it, and submits it on `asset-payments.kyc`. The record never
leaves the browser. The ledger stores only the account, the verifier, `seq`, the
dates and the record's hash: no personal data (ADR-066 I65).

It is a sibling of the [payments client](../payments-client/README.md), which
holders use: same stack (Vite, React, TypeScript, Tailwind, TanStack Query), same
look, same configuration-file pattern and dev proxy.

![A controlled vault](docs/screenshots/01-vault.png)

## Trust model

The console is a convenience. The ledger checks everything again at block time:
every signature over the exact body bytes, the threshold of the action's
current authority, the expiry, the command id's single use, and the power bits.
The console cannot make the ledger accept anything the signers did not sign.

- **Keys stay in wallets.** Each signer signs with CIP-30 `signData` (CIP-8). The
  console never asks for, holds or sends a private key.
- **What is signed is shown from the bytes.** The review decodes the body bytes
  that the wallets sign: vault, action, accounts (bech32 and hex), amount in
  display and base units, reason hash, expiry, command id and chain domain. It
  never shows the form's values.
- **Two encoders must agree.** The console encodes the body itself and asks the
  node's `issuer-commands/encode` for the same JSON. If the bytes differ, it
  refuses to sign. At submission it assembles the message itself and asks
  `issuer-commands/message`, which also pre-checks signatures, threshold, expiry
  and replay. If the two messages differ, it refuses to submit.
- **Each signature is checked before it counts.** Its payload must be the exact
  body, not a hash of it. Its COSE_Key and headers must fit the ledger's own
  profile (`CoseSign1Verifier`: kty OKP, alg EdDSA, crv Ed25519; only alg,
  kid and address in the protected header; at most 4,096 bytes per part), and
  read under the rules of the ledger's `StrictCbor` (definite lengths, unique
  map keys, a tag only at the root, depth 8, 512 items). An assembled command
  keeps Java's envelope limits both ways: each key once (lower-case hex), each
  COSE part 1 to 4,096 bytes, the whole message at most 65,536 bytes. Its
  address must be on the chain's network (from the node's info, never from a
  request file) and have a key credential, whose key hash is the COSE_Key's.
  The Ed25519 signature is verified with WebCrypto, or with `@noble/curves`
  where the browser has no Ed25519. A signature that is not verified is never
  collected or counted.
- **Only the configured node is contacted.** The page loads no fonts or scripts
  from elsewhere. The only exception is the Yaci DevKit wallet SDK, and only
  when `devkitWalletSdkUrl` is set (devnet).
- **The reason stays off the ledger.** The reason text (an order, a case number)
  is hashed locally with blake2b-256, and only the hash goes into the command.
  The console shows that hash. The text travels with a signing request only if
  the composer ticks the box.

## The multi-signature flow

1. **Compose.** Pick the vault and the action, then fill in the accounts
   (`acct_test1…`, 56 hex characters, or an address whose key opened the
   account), the amount, the reason and the validity. The console blocks what
   the ledger would certainly refuse:
   - a power that is not set (`ISSUER_POWER_ABSENT`);
   - a new admin or forced-transfer holder with a threshold below 2 while forced
     transfers are enabled (`THRESHOLD_TOO_LOW`);
   - for a forced transfer, an unregistered, frozen or held destination, or more
     than the source's available balance (`UNKNOWN_RECIPIENT`,
     `RECIPIENT_FROZEN`, `RECIPIENT_HELD`, `INSUFFICIENT_BALANCE`).

   **Encode and review** draws a fresh random `commandId` and sets `notAfterMs`
   within the chain's expiry window for issuer commands (`issuerMaxTtlMs` from
   `payments/info`, 24 h by default; `maxIntentTtlMs` on an older node), less a
   margin for clock skew. The default validity is an hour. **Encode** is enabled
   only after the accounts' reads have succeeded.
2. **Sign.** Connect a wallet. The console finds the wallet's addresses whose key
   belongs to an authority of this action and offers to sign with each.
   **Signatures** lists every authority path with each key's state and
   "n of M needed":
   - a role action: its role holder **or** the admin;
   - `SetRole`: the admin;
   - `RotateAdmin`: the current admin's threshold **and** the new admin's.
3. **Collect.** **Download .json** or **Copy as text** exports the signing
   request: the body bytes, the signatures so far, and optionally the reason
   text. It holds no secret. A co-signer opens it under **Command → Co-sign a
   request** in their own console, checks what it signs, signs with their
   wallet and sends their copy back. Paste or load it under **Collect from other
   signers** to merge it. The console keeps one signature per key, refuses a
   copy over other body bytes, and refuses any signature that fails the checks
   above.
4. **Submit.** Once a path's thresholds are met, **Assemble and submit** sends
   only the signatures that count, after the two-encoder check, then follows the
   issuer receipt: *Applied at height h*, *Refused: CODE* with the code in plain
   words, or *No receipt* after expiry. A command that does not authenticate
   writes nothing, so no receipt is final.

Signing request format (`yano-x/issuer-signing-request`, version 1):

```json
{
  "format": "yano-x/issuer-signing-request", "version": 1,
  "chainId": "…", "domainId": "…", "addressNetworkId": 0,
  "vaultId": "…", "commandId": "…", "notAfterMs": 1765000000000,
  "bodyHex": "85…",
  "reasonText": "optional",
  "signatures": [{ "keyHash": "…", "coseSign1Hex": "…", "coseKeyHex": "…", "label": "optional" }]
}
```

The body is what counts. On import, `domainId`, `vaultId`, `commandId` and
`notAfterMs` must agree with the decoded body, or the request is refused.

**Collect within the window.** A command expires at `notAfterMs`, which is at
most the chain's issuer window (`controls.issuer-max-ttl-ms`, 24 h by default)
after composition. On import, the body's domain must be this chain's, or the
request is refused. A signature imported while a wallet prompt is open is
merged into the latest session, not lost.

![Threshold met after a co-signer's copy is merged](docs/screenshots/03-threshold-met.png)

## Run it

```bash
cd examples/issuer-console
npm ci
ISSUER_NODE_URL=http://localhost:7070 npm run dev     # http://localhost:5191
```

The dev server proxies `/api` to `ISSUER_NODE_URL` (default
`http://localhost:7070`). `ISSUER_CONSOLE_PORT` changes the port. `npm run build`
writes a static site to `dist/`. Host it next to the node, or at any origin
whose `public/issuer-console.json` names the node:

| Key | URL parameter | Meaning |
|---|---|---|
| `nodeUrl` | `node` (dev server only) | The node's API base. The default is `/api/v1` (proxied). |
| `chainId` | `chain` | The asset-payments chain. If empty, the first hosted payments chain is used. |
| `apiKey` | | A submit key for the `asset-payments.issuer` topic, if the node requires one. It is sent only to `nodeUrl`'s origin. |
| `devkitWalletSdkUrl` | `devkit` (dev server only) | Loads Yaci DevKit's CIP-30 wallet SDK. Devnet only. |
| `networkLabel` | | A display label. |

## Node routes used

All are under `/api/v1/plugins/org.yanoproject.x.asset-payments/chains/{chain}/payments/`,
except the last two rows.

| Route | Use |
|---|---|
| `GET info` | Domain id, TTL, vaults with their current controls |
| `GET vaults/{vault}/controls` | Declared and current controls (removed powers are shown struck through) |
| `GET accounts/{account}` and `…/controls` | Registration, available balance, hold, freeze |
| `GET forced-transfers?vault=&before=&limit=` | Forced-transfer history, newest first, followed by `nextBefore` |
| `GET vaults/{vault}/frozen?before=` | The accounts frozen now, most recently first frozen first, with `freezeEffective` |
| `GET vaults/{vault}/issuer-receipts?before=` | The vault's issuer receipts, newest first |
| `GET issuer-receipts/{vault}/{command}` | One command's outcome, bound to the record value its proof covers |
| `GET refusal-codes` | The node's plain words for every refusal code (the console's table is the fallback) |
| `GET kyc/entries/{account}/{verifier}` | One pair's stored entry, trusted now or not (404 `KYC_ENTRY_NOT_FOUND`: none) |
| `GET accounts/{account}/kyc`, `GET kyc/verifiers` | KYC per asset, judged at the committed block time (null: unknown), and the known verifiers |
| `POST kyc/attestations/encode`, `POST kyc/attestations/message` | Attestation bytes and pre-check, compared with the console's |
| `POST issuer-commands/encode` | The node's canonical body bytes, compared with the console's |
| `POST issuer-commands/message` | Assembly and pre-check, compared with the console's |
| `GET /api/v1/app-chain/chains` | Chain discovery, when no `chainId` is set |
| `POST /api/v1/app-chain/chains/{chain}/messages` | Submission on `asset-payments.issuer` |

Numbers go to the encoders as decimal strings. A value above 2^63-1 is answered
`422 OUT_OF_RANGE`, a malformed or fractional one `400 INVALID_<FIELD>`, and the
console shows both in plain words. A receipt is the command's result (one per
command id): a second copy of the same command changes nothing. A looked-up
command id without a receipt reads "No receipt yet". For a submitted command,
a missing receipt is reported at the observed height and polled, and declared
final only once the committed block's own time is past the command's expiry,
never from this browser's clock. Validity is kept in integer milliseconds; the
minutes field only displays it.

## Tests

```bash
npm run check      # tsc
npm test           # vitest: unit and component tests
npm run build
npx playwright test   # mocked node, injected test wallets; writes docs/screenshots
```

- **Unit tests** cover:
  - the body, command and KYC attestation codecs against the shared vectors
    that `IssuerVectorsTest` asserts in Java
    (`ledgers/asset-payments/ledger/src/test/resources/asset-payments/issuer-vectors-v1.json`:
    every action, canonical key order, the wire-limit boundaries, a
    2-signature command, an attestation and a revocation);
  - strict decoding;
  - the reason hash;
  - CIP-8 signature checks: a signature over other bytes, from another network
    or with a mismatched key is refused, and a forged one fails to verify;
  - threshold tracking for role actions, `SetRole` and `RotateAdmin`;
  - signing-request export, import and merge;
  - the compose and submit cross-checks;
  - receipt binding;
  - forced-transfer pre-checks.

  The test signers use the ledger tests' `TestWallet` seeds, so their
  signatures equal the Java vectors' byte for byte.
- **Component tests** cover:
  - the review decoded from the body;
  - signer and threshold tracking;
  - expiry;
  - merging a co-signer's copy;
  - the reason hash display;
  - the forced-transfer warning and destination checks, unknown KYC included;
  - the KYC policy form;
  - reads gating **Encode**;
  - imports bound to another chain refused.
- **The Playwright e2e** runs against a mocked node API that encodes, verifies
  signatures and thresholds, and assembles messages, and against injected
  CIP-30 test wallets:
  - viewing a vault;
  - a 2-of-3 freeze signed in the browser and completed with a co-signer's
    signature made "on another machine";
  - a co-signer opening a request;
  - a forced transfer blocked by a frozen destination, then encoded to an open
    one;
  - the rotation's two-threshold path;
  - the frozen list, the vault's receipts with the node's refusal words, the
    KYC policy (ledger and L1) and the known verifiers;
  - a verifier attesting an account, with the record hashed locally.

## Layout

- `src/lib/issuer.ts`: the IssuerCommandV1 codec.
- `src/lib/cose.ts`: CIP-8 checks.
- `src/lib/signing.ts`: requests and thresholds.
- `src/lib/wallet.ts`: CIP-30.
- `src/lib/receipt.ts`: issuer receipts.
- `src/flows.ts`: compose, assemble and submit, and account checks.
- `src/components/`: the vault overview, the compose form, the signing session
  and the wallet picker.
- `e2e/`: the mocked end-to-end test.
