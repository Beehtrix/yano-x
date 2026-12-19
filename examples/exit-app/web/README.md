# Exit app: web

The browser half of the exit app: a static Vite + React + TypeScript page that connects a CIP-30 wallet, shows the
deployment and the wallet's exits, asks an exit builder (`../builder`) for an unsigned transaction, **checks that
transaction itself**, and only then asks the wallet to sign it. The builder holds no keys and is not trusted for
value; any builder for the same deployment works. See `../README.md` for the trust model and hosting.

## Run

The builder jar bundles this page and serves it at `/` (`http://localhost:8787/`), with the bundled
`exit-app.json` (`builderUrl` empty: the same origin). To develop it, or to host it on its own:

```bash
npm ci
EXIT_BUILDER_URL=http://localhost:8787 npm run dev   # http://localhost:5189, /api proxied to the builder
npm run build                                        # static files in dist/, host them anywhere
```

A separately hosted page names its builder in `exit-app.json` (`builderUrl`). The builder's jar can serve its own
`exit-app.json` instead of the bundled one with `--ui-config <file>`, or no page at all with `--ui false`.

The page loads `exit-app.json` from its own origin:

```json
{ "builderUrl": "", "maxFeeLovelace": "10000000", "manifestPin": "<64 hex>" }
```

- `builderUrl`: the builder's base URL; empty means this origin (`/api/...`). The builder must allow CORS from the
  page's origin.
- `maxFeeLovelace`: the highest fee the page lets a wallet sign. Default 10 ADA; values above 25 ADA are clamped.
- `manifestPin` (optional, recommended): the deployment manifest this site serves exits for. It is the sha256 (hex)
  of the manifest the builder serves at `/api/manifest`, as canonical JSON (object keys sorted, no whitespace, UTF-8)
  without its `l1`, `builderVersion`, `nodes`, `proofSources` and `dataAvailabilityLabel` fields (what describes one builder,
  not the deployment). The page computes it and shows it in the deployment panel:
  check the manifest, then copy the value here. With a pin, the page refuses any builder that serves another
  manifest, and the builder may be changed with `?builder=<url>` or in the page. Without a pin, `?builder=` is
  ignored (a link cannot switch the deployment), and a builder saved or typed in the page is used under a warning.
- `?manifestPin=<64 hex>` (in the link, optional): the digest of the manifest document the user's own node serves
  (`payments/deployment`); the payments client adds it to its exit link (ADR-072 D8). It is compared with the served
  manifest without the fields above and without the builder's derived `trustLabel`, `allowLists`,
  `programmableLogicBaseScriptHash` and `vaults`, which is the node's document. It can only add a refusal: the page
  refuses a builder serving a different manifest than the link expects, and with it reads the deployment from that
  document alone. It never replaces `manifestPin` and never enables `?builder=`.

The file ships with the site: if it cannot be fetched, answers with an error status or is not a JSON object, the page
shows an error with a reload button and builds and signs nothing (it never falls back to an empty configuration,
which would drop the pin and the fee cap).

No analytics, fonts or scripts from other origins; no network name is hard-coded (the wallet must be on the
manifest's network id).

## What the check enforces

`src/lib/txcheck.ts` decodes the unsigned Conway transaction (`src/lib/txdecode.ts`) and refuses it unless every rule
holds. Its inputs are the transaction bytes, the wallet's own answers (every page of `getUtxos()` plus
`getCollateral()`, refetched just before the check, and its addresses), what the user chose (the kind of action, the
exit card's amount, the BALANCE_EXIT recipient, a forced request's fields) and the deployment manifest. The builder's
`expected` payout can only raise the bar. A card whose displayed kind differs from its action's kind is not built.

For each transaction signed, a dishonest builder can make the wallet lose at most the fee cap plus the 5 ADA of
supplements (and the collateral at risk, at most 2 × the fee cap, if a script fails); the review shows each amount,
the supplements as "Added to script outputs from your wallet (not returned)" and the collateral as the collateral
inputs minus the collateral return.

Two kinds of wallet address are kept apart. A **key address** is one the wallet reported (used, unused, change, or
of one of its UTxOs) with one of its payment keys as payment credential, or the enterprise address of such a key.
A **smart-wallet address** is a CIP-113 programmable logic base of the pinned manifest (each `cip113Vaults[]` entry
names its own `deployment.plbHash`) staked to a wallet key: its spending depends on the manifest's script, so it is
accepted only as output 0 of a payout and never counts as wallet value. A BALANCE_EXIT or forced withdrawal from a
CIP-113 vault pays the smart wallet under that vault's own PLB.

| Rule | Refuses |
|---|---|
| 1 Wallet value | independent of the card: outputs to wallet key addresses (for a payout kind, not output 0) minus the wallet inputs the wallet reported, below −(fee + request deposit + 5 ADA of supplements) in lovelace, or below 0 for any token. The supplements may go to any manifest script output and are not returned |
| 2 Fee | a fee above the cap, or a fee that differs from the body's fee field |
| 3 Collateral | collateral the wallet did not report, a collateral return to anything but a wallet key address, collateral at risk above 2 × the fee cap, collateral tokens not returned |
| 4 Payout | for EXIT_CLAIM, BALANCE_EXIT, REFUND_* and FORCED_BURN: output 0 not paying a wallet key address, an address of a wallet payment key on the deployment's network (any stake credential) or a smart-wallet address at least the card's amount with every carried token (or `expected`, if higher); for BALANCE_EXIT, output 0 not exactly the recipient the page chose; an `expected` to another address than output 0, or for a kind that pays nothing |
| 5 Minting | any mint, except exactly one inbox token for FORCED_WITHDRAW / FORCED_RELEASE and only burns of inbox tokens for FORCED_BURN |
| 6 Signers | any required signer for EXIT_CLAIM, ACCEPT_PROVED, CONSOLIDATE, ENTER_EXIT_MODE, FORCED_BURN; more than one, or one that is not a wallet payment or stake key, for BALANCE_EXIT and REFUND_*; anything but exactly the requester (a wallet payment key) for FORCED_WITHDRAW / FORCED_RELEASE |
| 7 Network, validity | a body network id or a wallet output on another network; no TTL or a TTL in the past |
| 8 Transaction id | an id that is not blake2b-256 of the body bytes |
| 9 Outputs | an output paying anything but a wallet key address, a manifest script address or (output 0 of a payout only) a smart-wallet address; for a forced request, any script output but its one inbox output |
| 10 Body | certificates, votes, proposals, treasury fields, an auxiliary data hash or data, unknown fields, an invalid flag, withdrawals other than from manifest script reward credentials, a builder witness set that already has keys 0, 1 or 2 |
| 11 Forced request | an inbox output that is not exactly one, not at the inbox address, without exactly one token, over 5 ADA, or whose datum differs from what was entered (posting time outside the validity window) |
| 12 Inputs | an input the wallet did not report whose transaction in the build's `inputTxs` (blake2b-256 of its body bytes is the input's tx id) has no output at the input's index, or one that does not decode or does not pay a manifest script address; one whose creating transaction is missing (the builder's L1 API does not serve `txs/{h}/cbor`) is not refused but **warned**: the page lists it as unverified and enables signing only after the user ticks that they trust the builder's data source or checked it themselves; such an input at an address whose stake credential is a wallet payment or stake key (a smart wallet under any PLB), even when the manifest lists it; such an input without a spend redeemer at its index in the ledger's sorted input order (list or map form); for FORCED_WITHDRAW / FORCED_RELEASE, any input the wallet did not report. A UTxO at a wallet key the wallet did not list, or at the wallet's own smart wallet, cannot be spent outside rule 1, with or without a pin. Only the creating transaction's body is read (not its witnesses or metadata), and only the spent output must decode |

The page offers the builder at most 100 funding UTxOs: lovelace-only outputs at wallet key addresses with no datum
and no reference script, largest first (the requester key's first for a forced request). Discovery gets every address the wallet reports (used, unused,
change, reward, and those of its UTxOs, up to 1000).

After `signTx(tx, true)`, the page refuses signatures by keys other than those of the spent wallet inputs and the
required signers, adds only the wallet's vkey witnesses to the builder's witness set (its other entries are kept byte
for byte), recomputes the id, and submits with the wallet's `submitTx`, falling back to the builder's `/api/submit`.

## Tests

```bash
npm run check            # TypeScript
npm test                 # vitest: decoder, every check rule with negative cases, witness merge, flow, components
npx playwright install chromium
npx playwright test      # e2e against a mocked builder and an injected fake CIP-30 wallet
```

The tests build their transactions with a small CBOR encoder (`src/test/cborenc.ts`); they do not depend on the
builder. The fake wallet has no key material: it returns a canned witness set.
