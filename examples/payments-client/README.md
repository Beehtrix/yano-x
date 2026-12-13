# Payments reference client

A small web client for the `asset-payments` app ledger (issue #109 §3.1 and §7,
ADR-059 D13 and D14). It uses only standard CIP-30 calls, so an existing Cardano
wallet can register an account, deposit from L1, transfer, authorize and revoke a
session key, pay with that session key without a wallet prompt, and request
withdrawals. You don't need a Yano X wallet, and your Cardano keys stay in your
wallet.

| Operation | What the wallet does | How it reaches the ledger |
|---|---|---|
| Register | CIP-30 `signData` (CIP-8) | message on `asset-payments.intents` |
| Deposit | CIP-30 `signTx`, then `submitTx` | L1 transaction to the vault, credited by the deposit observer |
| Transfer | `signData` | message |
| Authorize or revoke a session | `signData` | message |
| Pay with a session | nothing: the browser's session key signs | message |
| Withdraw | `signData` | message; settlement pays it on L1 |
| Claim a held deposit | `signData` | `CLAIM_DEPOSIT` message (ADR-065 D8) |
| Release a held deposit | `signData` | `RELEASE_DEPOSIT` message (ADR-065 D9); the refund is a later L1 `RefundReleased` |

An **Explorer** tab shows every block and transaction on the chain to anyone,
without a wallet (see [Explorer](#explorer)).

Network names are never hard-coded. The client reads the chain's intent domain
from the node and refuses a wallet whose `getNetworkId()` doesn't match the
chain's address network id. The same build works against a devnet, preview,
preprod or mainnet node.

## Identifiers

Three identifiers appear in the client. They are different things, and all of
them are written for the chain's network: the intent domain's address network
id, where 1 is mainnet and 0 (any other value) is a testnet.

| Identifier | What it is | How the client writes it |
|---|---|---|
| Account id | The ledger's name for an account: `blake2b-224("acct\0" ‖ initial credential kind ‖ key hash)` (ADR-059 D14a). It is fixed when the account registers and stays the same after an owner rotation. It is not an address and holds nothing on L1. | Bech32 over its 28 bytes (BIP-173, the codec CIP-19 addresses use) with HRP `acct` on mainnet and `acct_test` on a testnet, for example `acct_test1h8srr6086wultxhxturgqcyglxn3m4nxymq3dw826pewvzu7whj`. The hex form (56 characters) is shown next to it on the account card, the account page, transaction details and every review. |
| Owner | The key that currently owns the account (`owner` in the account view): a payment key or a stake key. | The L1 address of that key alone. A payment key is an enterprise address (CIP-19 type 6, header `0x60 \| network`), shown as **Owner (payment key)**: `addr_test1v…` / `addr1v…`. A stake key is a reward address (type 14, header `0xe0 \| network`): `stake_test1u…` / `stake1u…`. |
| Wallet address | The address the connected CIP-30 wallet registered with and signs with, usually a base address with a stake part. | Its own bech32, labelled **Your wallet address** on the account card. |

The account is owned by the wallet's key, so people can pay it by the account id
or by any address of that key: the address resolves to the account its key's
credential derives to. **Send**, session payments and payment requests take
either. The client parses what was typed (checksum, prefix, network), resolves
an address through `addresses/{addressHex}`, and derives the account id itself
as well. It shows the account and whether it is registered before the review,
and the review shows the address as typed and the account paid, as bech32 and
hex. It refuses, before anything is signed:

- an account id or address for the other network, with a message such as "This
  is a mainnet account id; this ledger is on testnet";
- a bad checksum, mixed case, or a wrong length;
- an account that isn't registered (the ledger would reject it with
  `UNKNOWN_RECIPIENT`);
- an address whose key no longer owns the account it derives to (after an owner
  rotation). An account whose owner rotated to a new key can't be found from
  the new key's address, so pay it by its account id;
- a node whose answer for an address is neither the account derived here nor an
  account whose committed owner is that address's key.

Search, explorer links (`#/explorer/account/acct_test1…`) and the **Act for
another account** field accept both forms. Links the client makes use the
bech32 id, and old hex links still work.

## Screens

The client is a single-page React app styled as a sibling of the Yano X client
showcase: the same light Yano X brand tokens, type (Inter, Space Grotesk,
JetBrains Mono), cards, badges and header.

| Screen | What it shows |
|---|---|
| Welcome | The chain, its network badge (from the intent domain) and the assets in the vault registry, with a Connect button. |
| Wallet picker | Every CIP-30 wallet injected into the page (`yano`, `yacidevkit`, Eternl, Lace, ...), the stake-key option, and the "Unsupported wallet" message for a wallet without `signData` or on another network. |
| Onboarding | Registration as one step: sign a message, no L1 transaction and no fee. |
| Dashboard | The account id (bech32, with its hex and the owner's address under **hex and owner**), **Your wallet address**, per-asset balance cards (available, reserved with a "partial" badge, min-ADA credit, registry status, the full asset id, a lane's listing badge and a **Verify proof** button), the held deposits, action buttons, and tabs for sessions, withdrawals and the ledger (intent domain and vault registry, each vault with its kind, listing source, lane state and proof, and the open vault's id, address, lane count and credit gate). |
| Held deposits | ADR-065: deposits of a token that the ledger does not credit yet (`UNCREDITED(PENDING_LISTING)`), from the account's held index. Each card shows the amount, the policy id and asset name, the listing source (or **Unlisted**), the lane's state (**Creditable**, **Not funded**, **Deposits held**), the record's reason, and **Claim** and **Release** buttons, each enabled only when the ledger would accept it now. A disabled button says why in the ledger's own words. **Find a deposit by its L1 output** reads a deposit beyond the 32-entry index, or a lovelace-only one, by transaction id, output index and token. An exit-mode banner disables both actions. |
| Activity | Every action this tab submitted, followed to its receipt (`ACCEPTED`, `REJECTED <reason>` with a readable explanation, or `EXPIRED`) or deposit record, with a **Verify receipt** button. |
| Deposit | Asset and amount, then the review decoded from the transaction, `signTx`, and a status that follows the deposit to `CREDITED` (or **HELD** for a held deposit). The asset list has the registry's dedicated vaults and lanes, each with its policy id and, for a lane, its listing source, and then **Other tokens in your wallet**: any token the wallet holds that the registry does not list. Choosing one, or a lane that is not creditable yet, shows the held warning before anything is built. |
| Send | Recipient (account id, bech32 or hex, or a Cardano address), resolved to its account with its registration before the review; asset and amount; then the review with the address and the account in both forms. |
| Session | Limits and expiry, one wallet prompt. The session card shows used and remaining limits, pays without a prompt, and has **Revoke**. |
| Withdraw | Amount (or everything available), the min-ADA credit a token payout carries, destination address and the `RESERVED` -> `SETTLING` -> `PAID` tracker, with the L1 payout tx link. A token withdrawal below the chain's `minQueuedVaultLovelace` is refused before signing (see below). |
| Pay request | Paste a payment request link (or its QR payload) to preview and pay it, or make a link for your own account. |
| Review sheet | The last step before every wallet prompt (see below). |
| Explorer | Public chain data with no wallet: the latest blocks and transactions, block, transaction and account pages, and search (see [Explorer](#explorer)). |

| | |
|---|---|
| ![Welcome](docs/screenshots/01-welcome.png) | ![Wallet picker with the unsupported-wallet message](docs/screenshots/02-wallet-picker.png) |
| ![Onboarding](docs/screenshots/03-onboarding.png) | ![Register review](docs/screenshots/04-review-register.png) |
| ![Dashboard](docs/screenshots/10-dashboard.png) | ![Withdrawals](docs/screenshots/11-withdrawals.png) |
| ![Deposit review, decoded from the transaction](docs/screenshots/06-review-deposit.png) | ![Deposit credited](docs/screenshots/07-deposit-credited.png) |
| ![Send to an address, resolved to its account](docs/screenshots/08-send-by-address.png) | ![Transfer review with the address and the account](docs/screenshots/08-review-transfer.png) |
| ![Authorize a session](docs/screenshots/09-session-authorize.png) | ![Withdraw](docs/screenshots/12-withdraw.png) |
| ![Pay request](docs/screenshots/13-pay-request.png) | |

![Phone width](docs/screenshots/14-phone.png)

### Payment requests

A payment request is a link that asks for an exact amount of one asset to one
account on one chain:

```
<client>#/pay?v=1&chain=<chainId>&to=<recipient>&asset=<lovelace | policyId.assetNameHex>&amount=<base units>&memo=<text>
```

Links the client makes carry the requester's bech32 account id in `to`. It also
accepts a 56-hex account id (older links) or a Cardano address, which it
resolves like a typed **Send** recipient. The amount is in base units and the
asset is the full asset id, so a link doesn't depend on the node's display
metadata. The client refuses a link for another chain, for a recipient on the
other network or with a bad checksum, for an unregistered recipient, for an
asset this ledger has no vault for, or for your own account. Paying it is an ordinary owner-signed transfer with the usual review.
The memo is the requester's own text: it appears as "unverified" and isn't
signed. Opening the client with such a link opens the pay sheet once the
account is registered.

## Explorer

The **Explorer** tab (`#/explorer`, next to **Wallet** in the header) is a block
explorer for the payments chain. It reads only public chain data, so it works
without connecting a wallet.

| Page | What it shows |
|---|---|
| Overview (`#/explorer`) | Tip height, block count, last block time, state root and vault count. A live list of the latest blocks (height, age, messages, certificate signatures, short state root) and a list of the latest transactions that streams new messages as they are finalized. Both have **Load older**. |
| Block (`#/explorer/block/{height}`) | The header as the node reports it (time, state root, messages root, previous block hash, proposer, signatures), previous/next, and its decoded transactions. |
| Transaction (`#/explorer/tx/{messageId}`) | Every decoded field (intent id, the account and, for an owner signature, its signing key as an owner address, recipient, amount in display and base units, asset id, vault, L1 address, session terms, nonce, expiry, intent domain), the message's position, topic and sender, the raw body and signed envelope (collapsible), and the receipt or deposit record with **Verify** and any withdrawal claim with its L1 payout link. |
| Account (`#/explorer/account/{acct…}`) | The bech32 account id with its hex, registration, the owner as an L1 address, balances with **Verify proof**, the account's transactions, and its withdrawals. |

Each transaction row shows its kind (Register, Transfer, Session authorize,
Session pay, Revoke session, Withdraw, Rotate owner, Deposit (L1), Payout (L1),
L1 observation, Governance), from and to, the amount in display units, the block
height and index, the age, the outcome (Accepted, Rejected with its code and a
readable reason, Credited, Uncredited) and, for deposits and payouts, the L1
transaction (linked through `explorerTxUrl` when it is a plain 64-hex id). A
message that does not decode is an **Unknown message** with its topic, size and
the reason.

The search box takes a block height, a message id or intent id (64 hex), an
account id (`acct…` bech32 or 56 hex), or a Cardano address (bech32 or raw hex),
and refuses an id or address for the other network. An intent id is found
through its receipt's height and the message there whose envelope hashes to it.
An address resolves through `addresses/{addressHex}`; the client derives the
account id itself as well and follows the node only to that account, or to an
account whose committed owner is the address's key. Account links use the
bech32 id; an old hex link opens the same page and the address bar switches to
the bech32 link.

| | |
|---|---|
| ![Explorer overview](docs/screenshots/explorer-overview.png) | ![A block](docs/screenshots/explorer-block.png) |
| ![A transaction with its receipt verified](docs/screenshots/explorer-tx.png) | ![An account](docs/screenshots/explorer-account.png) |

### How the explorer treats node data

Everything the explorer shows comes from the node and is untrusted:

- **As reported by the node.** Every page says so. Blocks, messages and their
  order are the node's report. The client decodes message bodies itself; it
  doesn't take a decoded form from the node.
- **Verified only by a proof.** An outcome counts as verified only after its
  **Verify** check passes. The outcome is read from the receipt or deposit record
  *value* that the state proof covers, not from the view's JSON (a view whose
  JSON disagrees with its value is shown as **Inconsistent**). A deposit
  record's key is derived from the message itself (`ap/deposit/` plus the
  claim's deposit id), so a node can't prove some other record in its place.
- **Receipts are outcome records (ADR-059 D14, r28).** The ledger keeps no
  `ap/receipt/` state. A receipt comes only from `receipts/{intentId}` with an
  outcome proof (the record, its Merkle path to the block's outcome root, the
  block's entry that carries that root, and a state proof of the entry at the key
  the client derives from the record's height), which this client verifies itself
  (`lib/outcomes.ts`, `lib/mpf.ts`, byte for byte the Java verifier through
  shared vectors), for this chain's receipt source (the payments component id on
  a composite chain) and the intent id computed from the signed envelope. The
  outcome shown is the verified `ReceiptV1` body's, bound to the message's block:
  a receipt of an earlier block marks the message a **Replay** that changed
  nothing.
- **A valid proof is not an authenticated root.** The badge says **Verified on
  L1** only when the client resolved the anchor transaction itself through
  `l1ApiUrl` (the output carrying `anchorThreadUnit` whose datum names this
  chain, height and root). Otherwise it says **Proof valid — root reported by
  node**; a root that was never anchored is also labelled "committed, not
  anchored". `NOT_INDEXED` is "historical outcome unavailable" (never "not
  executed"), with whether the single-use marker is in state;
  `STATE_PRUNED`, `NO_ROOT` and `INTEGRITY` are explained. **Save proof**
  downloads the record and its proof captured with that verdict (public data
  only); it verifies later against its own anchor, which is re-resolved on L1
  when `l1ApiUrl` is set.
- **Bounded decoding.** The decoder reads only the ledger's own forms, refuses a
  body over 64 KiB or nested deeper than 8 levels, and never throws: anything
  else becomes an unknown message. Node responses are checked field by field
  (heights, hex ids, string lengths), and a page that still can't render the
  node's data fails alone, behind an error boundary.
- **Text only.** Node strings are rendered as text, never as HTML. Internal
  links are built from checked heights and hex ids only.

### Endpoints the explorer reads

All under `/api/v1`, chain-scoped:

| Endpoint | Used for |
|---|---|
| `GET app-chain/chains/{chain}/tip` | Tip height and state root (polled every 3 s, every 15 s while the stream is live) |
| `GET app-chain/chains/{chain}/blocks?limit=` | Latest blocks and the last block time |
| `GET app-chain/chains/{chain}/blocks/{height}` | Block pages, and the messages behind the transaction lists (cached: a finalized block never changes) |
| `GET app-chain/chains/{chain}/messages/{messageId}` | Transaction pages and search |
| `GET app-chain/chains/{chain}/stream` | The live transaction list (SSE `app-message` events), with polling as the fallback |
| `GET …/payments/info` | Vaults (tickers, decimals) and the deposit observer's topic |
| `GET …/payments/receipts/{intentId}` | Intent outcomes, with their outcome proofs |
| `GET …/payments/vaults/{vaultId}/deposits/{txId}/{index}` | Deposit outcomes |
| `GET …/payments/accounts/{accountId}` and `…/withdrawals` | The account page |
| `GET …/payments/addresses/{addressHex}` | Address search |
| `GET app-chain/chains/{chain}/state/proof/{key}?height=`, `POST …/proof/verify` | **Verify** |

The node has no per-account message index (every message is sent by a member
key, so `messages/by-sender` doesn't find an account), so the account page scans
the newest 50 blocks and offers **Scan 50 older blocks**, up to 500. The latest
blocks list pages up to 100 blocks; further back, open a block and use
previous/next, or search a height.

## The open vault (ADR-065)

A chain may have one open vault next to its dedicated vaults. It holds any native
token at one address. Governance lists a token as a **lane** with `ASSET_REGISTER`;
a deposit of an unlisted token, or of a lane that is not creditable yet, is
**held**: recorded `UNCREDITED(PENDING_LISTING)`, never a balance.

- **Lanes next to vaults.** `info` lists dedicated vaults and lanes. Each entry
  has `kind` (`DEDICATED` or `LANE`) and `listing` (`GENESIS`, or `GOVERNED` with
  its height). The client shows the policy id and the listing source next to
  every lane ticker (selects, balance cards, the registry table and held cards),
  and never identifies a lane by its ticker alone. It also recomputes each lane's
  id as `laneId(domainId, asset)` (`src/lib/lanes.ts`) and marks a mismatch.
- **Funded and the gate.** A lane credits only when its recorded top-ups reach
  the open vault's continuation floor, its shards are bootstrapped, the anchor
  gate is open and its status admits deposits (D6). `funded` is exactly gate 1;
  `creditBlockedBy` lists every unmet gate by the ledger's codes. `openVault`
  carries the genesis settings (address, script hash, backend, `maxLanes`,
  `continuationFloor`, `genesisLanes`), so an unlisted token can be deposited
  before any lane is listed, and a lane not among the genesis lanes is
  `GOVERNED`.
- **Held deposits.** The account view lists the held index (at most 32). **Claim**
  sends `CLAIM_DEPOSIT` and **Release** sends `RELEASE_DEPOSIT`, each one owner
  signature through the review sheet. The review names the amount, asset id,
  listing, lane id, deposit id and L1 output. Both are refused before the review
  when the ledger would reject them, and `intents/message` pre-checks them again.
- **What is signed is what was reviewed.** Before a claim or release the client
  recomputes the deposit's scope (`laneId(domain, asset)`, or the `OpenVaultId`
  for no single token) and `depositId(scope, tx id, output index)`
  (`src/lib/lanes.ts`, the Java formula) and refuses if either differs from what
  the node reported.
- **What its node reports.** The client displays the deposit records, held
  entries, verdicts, guidance and receipts its node reports. **Verify** runs
  the node's proof verifier on demand.
- **Lookups stay current.** A dedicated asset is looked up under its vault and
  then, on a chain with an open vault, under its lane id, with the entered token
  sent as `unit` on every read. The lookup (scopes and token) is kept and run
  again at every new committed point, a miss included (`found: false` or
  `404 UNKNOWN_VAULT`). While a record is re-read the last one stays shown with
  its guidance marked as re-reading; a failed read shows "Unavailable" with
  Retry and is retried, never "No deposit is recorded".
- **Credited, held or never credited.** A deposit to a dedicated vault or a
  creditable lane is credited at admission if the amount fits the account's
  balance limits: the instructions say `CREDITED_IF_FITS` (they probe the
  headroom with the smallest credit) and the builder, which knows the amount,
  says `CREDITED`. One of an unlisted token, or of a lane not yet funded,
  bootstrapped or anchored, is held and claimable later. One the ledger would
  never credit (deposits paused, exit mode, the deposit credit checks, a token
  under a CIP-113 policy, or any unlisted token once every lane under
  `max-lanes` is taken, so it could never be listed) is refused by the
  instructions and `deposits/build` (`NEVER_CREDITED`), with the reason. The
  deposit sheet shows the node's instructions verdict (re-read whenever the
  chain's committed point or freeze changes) and builds nothing while it is
  being read or when it refuses. The verdict counts only if it is a known
  outcome for the target asked (`vaultId`); any coded 4xx is a definitive
  refusal, shown with its message and not retried; a failed read shows Retry
  and is retried. The client also refuses a change address the open vault
  cannot refund to (`payableRefundAddress`). Before the review, the builder's answer must be for
  this target (`vaultId`, `resolution`) with an outcome it can give: exactly
  `CREDITED` for a dedicated vault or listed lane (credited at admission,
  judged with the exact amounts) or `HELD` (a lane or unlisted token,
  `held: true`). `NEVER_CREDITED`, the instructions' `CREDITED_IF_FITS`,
  `CREDITED` for an unlisted token, an unknown value or a contradiction stops
  the flow: no review, no signature.
- **Own receipts only.** A claim or release (or any intent) is shown accepted
  only from a receipt that names its own intent id and action. While the
  receipt cannot be read the card says "Unavailable" and keeps checking; it
  shows EXPIRED only when the node reports no receipt after the intent's expiry
  plus a grace period.
- **Reasons are facts.** A reason code's text (badges, tooltips, toasts) says
  what the ledger recorded; what to do next comes only from the node's current
  guidance.
- **One committed point.** Every API answer that combines several reads (the
  registry, floors, gate, freeze, held records and their verdicts) is read at one
  committed height and root; if the chain commits in between, the node reads
  again, and answers BUSY if it keeps moving. The claim and release verdicts are
  the ledger's own codes (`asset-payments/deposit-actions`), plus
  `ACCOUNT_NOT_REGISTERED` when the owner must register first (an
  `UNKNOWN_BENEFICIARY` deposit is released after registration).
- **Refund after a release.** Releasing does not move funds. The depositor's
  refund key then signs an L1 `RefundReleased` transaction that pays the refund
  address in the deposit datum, once an anchor at or after the release height is
  on L1. The client shows the node's guidance for it under the accepted release
  in the activity list, and in the deposit lookup; toasts state only what
  happened. It does not build that transaction yet.
- **Recovery guidance.** What the owner of a deposit can do is computed by the
  node, which has every fact (`DepositRecovery`: the deposit route's and held
  entries' `recovery`; shape and cases in `recovery-vectors-v1.json`). The
  client only renders it (`src/lib/recovery.ts`), for the record it reports, and
  re-reads it whenever the chain's committed point or freeze changes; while it
  is behind or being read it shows "Unavailable" and the Claim and Release
  buttons are disabled. Normal mode: claim as the ledger's own claim verdict
  allows (now; when the lane is creditable; after making room; after
  registering), once listed, or only if governance can list an unknown token;
  release now, or after registering, as the ledger's release verdict allows;
  release only; `RefundReleased` once an anchor covers the release; a
  dedicated record only through a governed sweep. Exit mode: never a release;
  `RefundUncredited` for an uncredited record in the frozen root,
  `RefundAbsent` for one written after it, every alternative with its condition
  when the frozen root cannot be established, and `BalanceExit` for a credited
  one if the holder's exit leaf in the frozen root holds it. That leaf is read
  only when the freeze was recorded at its frozen height (the live leaf is then
  the frozen one; otherwise the frozen root's leaf is named as the condition).
  The tracker shows this guidance for credited deposits too. Every refund needs a payable refund address (a malformed
  datum: a valid refund address and refund key).
- **Exit mode.** Once the ledger records exit mode, every claim, release and
  credit is refused. The client shows a banner and disables both actions; held
  deposits are refunded on L1 from their own outputs against the frozen root,
  as the node's exit-mode guidance says, never a release. A dedicated vault's record is
  never released, and gets no release advice.
- **Release-only held deposits.** A held deposit of a token that can never be
  listed with the current registry (every lane taken, or a CIP-113 policy) is
  shown as release-only, never "held until listed".

## Stack and layout

React 19, Vite, Tailwind CSS 4 (`@tailwindcss/vite`), TanStack Query,
lucide-react and clsx, with TypeScript, at the exact versions in
`package.json`. The UI never decides what is signed: that logic is plain
TypeScript.

| Path | Role |
|---|---|
| `src/lib/` | The tested logic: the intent encoder, CBOR, COSE, deposit verification, CIP-30 wallet access, session keys, proof binding, configuration and the API client. Also readable error codes (`errors.ts`), payment request links (`payrequest.ts`), the bech32 codec (`bech32.ts`), network-aware account ids, owner addresses and recipients (`ids.ts`), and recipient resolution with the node (`recipient.ts`), and the ADR-065 lane and open-vault ids (`lanes.ts`). |
| `src/flows.ts` | Every action, independent of the UI: the intent pipeline (encode, cross-check, review, sign, pre-check, submit), deposit build and verification, sessions, proofs. |
| `src/state.tsx` | Configuration, chain, wallet and account state, the polled views, the activity this tab submitted, toasts and the pending review. |
| `src/components/` | Screens, flow sheets and the review sheet; `HeldDeposits.tsx` is the held-deposit section, its lookup and the refund hint. |
| `src/components/explorer/` | The Explorer: overview, block, transaction and account pages, transaction rows, search, and its queries and SSE stream (`hooks.ts`). Its decoder, chain-response checks, row mapping and search live in `src/lib/` (`explorer.ts`, `chain.ts`, `txrow.ts`, `search.ts`). |
| `src/route.ts` | The hash routes: the wallet (`#/`, `#/pay?…`) and the explorer (`#/explorer…`). |
| `src/ui.tsx`, `src/index.css` | UI primitives and design tokens, adapted from the client showcase. |

Every read goes through TanStack Query. Receipts, deposit records and
withdrawals keep polling, also in a background tab, until they reach a terminal
state (a receipt, a deposit record, `PAID`), so a status never stops half way.

## How an action is signed

1. The client encodes the `IntentEnvelopeV1` itself (`src/lib/intents.ts`). The
   encoder is tested byte for byte against the Java vectors in
   `ledgers/asset-payments/ledger/src/test/resources/asset-payments/intent-vectors-v1.json`,
   which cover every action including `CLAIM_DEPOSIT` and `RELEASE_DEPOSIT`.
2. It asks the node's `intents/encode` route to encode the same intent, and
   refuses to sign if the two encodings differ.
3. It shows the review sheet with the fields that matter: action, the amount in
   display units and in base units, the full asset id (`policyId.assetName`
   hex), the recipient, the account, the chain id, genesis id and network of the
   intent domain, and the expiry. The base units and asset id are what the
   ledger executes, so a node that lies about a ticker or decimals shows up here.
   The exact bytes are under a disclosure.
   Wallets show a `signData` payload as hex, not as a Cardano transaction. Check
   the fields in this sheet before you approve. Values are never shortened in
   the review.
4. The wallet signs (`signData(address, envelopeHex)`). Before submitting, the
   client checks that the COSE_Sign1 payload is exactly the envelope and that its
   protected `address` is the account's signing address.
5. The `intents/message` route wraps the signature as a `PaymentsMessageV1` and
   pre-checks it the way the ledger's admission will (advisory, against this
   node's committed state and clock). The client compares the wrapped bytes with
   its own wrapping.
6. The client submits through the host's ordinary SUBMIT route,
   `POST /api/v1/app-chain/chains/{chain}/messages`, where the ledger's admission
   authorizes the intent again. The domain API can't submit: the host gives
   domain APIs no submission.
7. The client polls `receipts/{intentId}` until the receipt is committed. A
   receipt is `ACCEPTED` or `REJECTED` with a reason, shown with a readable
   explanation (`src/lib/errors.ts`). An intent that never executes has no
   receipt and expires.

A session payment skips steps 3 and 4: the browser's session key signs, with no
review and no wallet prompt, and the grant's limits bound it.

Session keys are WebCrypto Ed25519 keys with a non-extractable private key. They
are kept in this browser profile's IndexedDB. A grant allows only `TRANSFER`,
within its per-payment and total limits, until its expiry (at most 24 hours in
this client) or until the owner revokes it. A session can never withdraw. The
client deletes a local key once its grant has expired, was rejected or revoked,
or its authorizing intent expired unexecuted.

## How a deposit is checked

The domain API builds the unsigned deposit, but the client doesn't trust it. Before
the wallet's `signTx`, `src/lib/deposit.ts` decodes the CBOR and refuses it
unless:

- every input is one of the wallet's own `getUtxos()` UTxOs;
- exactly one output pays the vault address from the vault registry the client
  read at startup from the configured node, not the build response;
- that output carries the exact `DepositDatumV1` the client computes itself
  (beneficiary account, refund address and refund key hash), and exactly the
  vault's asset in the requested quantity;
- every other output pays the wallet's change address, with no datum or script;
- the body has only inputs, outputs, fee, TTL and validity start: no
  certificates, withdrawals, mints, collateral or required signers;
- the fee is at most `maxDepositFeeLovelace` and a TTL is set.

The client computes the transaction id itself. The review shows the decoded
values, not the API's summary.

## Payments domain API

The API is served by the `org.yanoproject.x.asset-payments` bundle at
`/api/v1/plugins/org.yanoproject.x.asset-payments/chains/{chain}/payments/`.
Every route is `READ`. Amounts are decimal strings. Every fact carries its state
key, value and `proofPath`: the host's native proof route, relative to `/api/v1/`,
pinned to the committed height the answer was read at.

| Method and path | Returns |
|---|---|
| `GET info` | Intent domain, topic, TTL, vaults (asset id, ticker, decimals, status, address, `kind`, `listing`; a lane's `floor`, `funded`, `creditable`, `creditBlockedBy`), withdrawal settings (`minAdaPayout`, `payoutLovelaceCap`, `minQueuedVaultLovelace`), domain status, `openVault`, `exitMode` |
| `GET accounts/{accountId}` | Owner credential; per vault and lane: available, reserved, reserved min-ADA, min-ADA credit, each with its proof; `held`: the held index with each record and its `claim` and `release` state |
| `GET accounts/{accountId}/sessions` | Grants with key, actions, limits, used and remaining amounts, expiry |
| `GET accounts/{accountId}/withdrawals?before=&limit=` | The account's claims, newest first: amount, recipient, `RESERVED` / `SETTLING` / `EXIT_ONLY` / `PAID` / `PAID_MISMATCH`, L1 payout tx id |
| `GET addresses/{addressHex}` | Credential kind, key hash and the account id it owns |
| `GET receipts/{intentId}` | Receipt with its outcome proof and root (anchored, else committed), or `found: false` with `status: NOT_INDEXED` and `used`; for an accepted withdrawal, its claim |
| `GET withdrawals/{claimId}` | One claim and its lifecycle |
| `GET vaults/{vaultId}/deposit-instructions?address=&account=` | Vault address and exact inline datum. Refused while the beneficiary is unregistered. |
| `GET assets/{unit}/deposit-instructions?address=&account=` | The same for any asset (`lovelace`, or policy id and asset name in hex): its dedicated vault, its lane, or the open vault for an unlisted token, with `resolution`, `held` and `warnings` |
| `GET vaults/{vaultId}/deposits/{txId}/{index}` | Deposit record: `CREDITED`, `UNCREDITED` with a reason, and so on. Under a lane id or the `OpenVaultId` also `scope`, `claim`, `release` and, for a released record, `refund` |
| `POST deposits/build` | Unsigned deposit transaction CBOR built from the wallet's `getUtxos()`, for a `vaultId` or any `asset`, with `outcome` (`CREDITED` or `HELD`); a deposit the ledger would never credit is refused (`NEVER_CREDITED`) |
| `POST intents/encode` | Canonical envelope bytes and intent id for a JSON-described intent |
| `POST intents/message` | `PaymentsMessageV1` body for a `signData` result or a session signature, after an advisory authorization pre-check |
| `GET vaults/{vaultId}/controls` | ADR-066: a controlled asset's declared and current controls: powers, the admin's and each role's M-of-N key hashes, trust labels, the issuer pause, with proofs |
| `GET accounts/{accountId}/controls` | ADR-066: the members' hold (every asset) and, per controlled asset, `frozen`, `issuerPaused`, `canSend`, `canReceive`, with proofs |
| `GET forced-transfers?account=&before=&limit=` | ADR-066 D5: forced-transfer records, newest first, each with its proof |
| `GET issuer-receipts/{vaultId}/{commandId}` | ADR-066 D3: an issuer command's receipt (outcome and refusal code) |
| `GET refusal-codes` | The refusal codes in plain words, preferred by the client; its own table (`lib/errors.ts`) is the fallback |
| `GET accounts/{accountId}/kyc` | ADR-066 D6a: the account's KYC per controlled asset, judged at the committed block time (null: unknown) |

`SETTLING` means the claim is in a settlement batch whose result isn't recorded
yet. It is telemetry, not a consensus status. `PAID` is set only by the payout
observer, and the L1 payout transaction id comes with it.

`EXIT_ONLY` is a reserved token claim whose min-ADA (`vaultLovelace`) is below
the chain's `minQueuedVaultLovelace` (`settlement.min-queued-vault-lovelace`,
ADR-059 D11). The ledger never puts it in a settlement batch, because its payout
would need min-UTxO from the operator's fee wallet, so only `Exit` can pay it.
The client refuses such a withdrawal before the review and labels an existing
one **Payable by exit**. The same holds for a forced `ALL` withdrawal of a balance
below the payout minimum (ADR-066 D4): it is reserved, never queued, and paid by
`Exit`, where the relayer or the holder adds the missing lovelace. Tokens received by transfer carry no min-ADA credit, so their
owner has to deposit the asset from Cardano before withdrawing it (ADR-059
Q19).

The `deposits/build` body is
`{vaultId | asset: {policyId, assetName}, quantity, lovelace?, changeAddress, utxos: [cip30 utxo hex], beneficiaryAccount?}`.
Fees use the linear fee rule, priced with the node's current L1 protocol
parameters, and count one witness per payment key of the inputs actually spent.
The transaction is valid until two hours of slots past the node's L1 tip. The
route refuses to build without a known tip (`L1_TIP_UNKNOWN`) or protocol
parameters (`L1_PARAMETERS_UNAVAILABLE`).

`deposit-instructions` and `deposits/build` refuse a vault whose
`activeFromSlot` the L1 tip hasn't reached (`VAULT_NOT_ACTIVE`), and a datum
larger than the deposit observer reads (`observers.<id>.datum.max-bytes` and
`datum.max-depth`, `DATUM_TOO_LARGE`). `info` reports both bounds as
`depositDatumBounds`.

An accepted withdrawal's receipt names its claim through the ledger's
`intent-claim/<IntentId>` entry, with that entry's proof as `intentLinkProof`.

## Asset controls (ADR-066)

A CIP-113 asset can declare issuer controls at genesis: freeze accounts, force
transfers, pause transfers. The ledger's members can also hold an account for
every asset, and can remove (never add) an issuer power. The client shows them
where a holder decides:

- **Per asset**, on the welcome page, each balance card and the ledger panel:
  the trust labels in plain words ("Issuer can freeze accounts", "Issuer can
  force transfers", "Issuer can pause transfers") and, under **Issuer
  controls**, the issuer admin's and each role's M-of-N with its key hashes. A
  role without its own holder is the admin's.
- **Per account and asset**, on the dashboard and the explorer's account page:
  **Frozen** (the issuer, this asset), **Held** (the members, every asset) and
  **Paused by issuer** badges, with what is refused, and the account's KYC
  status where the asset requires KYC (`accounts/{id}/kyc`): verified by which
  verifier and until when, or what is missing. KYC is judged at the committed
  block time (`checkedAtBlockTimeMs`). When the node cannot judge it, it
  answers null, shown as "unknown", never as unverified. The ledger's KYC
  policy and the L1 token's own KYC checks (`l1Kyc`) are shown apart. The
  ledger stores only the verifier, the dates and a hash of the verifier's own
  record.
- **Before signing**, a send that the ledger would refuse is blocked with its
  code and meaning, in the order of the ledger's handler:
  1. the members' asset status, before the recipient is looked at
     (`TRANSFERS_PAUSED`), then the recipient check, then the issuer pause from
     the asset's entry in `payments/info` (`ASSET_PAUSED_BY_ISSUER`);
  2. the sender's hold, freeze and KYC (`ACCOUNT_HELD`, `ACCOUNT_FROZEN`,
     `KYC_REQUIRED`);
  3. the recipient's hold, freeze and KYC (`RECIPIENT_HELD`, `RECIPIENT_FROZEN`,
     `RECIPIENT_KYC_REQUIRED`).

  KYC is read from `accounts/{id}/kyc`. A false `canSend` or `canReceive` that
  no other flag explains is also read as missing KYC. A voluntary withdrawal is
  blocked by a retired (`ASSET_RETIRED`) or held (`ASSET_HELD`) asset, then by
  the issuer pause, a hold or a freeze: neither KYC nor the members' transfer
  pause gates it. The ledger decides again at block time.
- **Next to every restriction**: ledger controls never block deposits, forced
  withdrawals or exits; the asset's own L1 rules and the vault's status still
  apply (ADR-066 I59, I62). The note says whether the vault's status permits
  deposits (not while the asset is held or its deposits are paused), and that
  exit mode credits none; it never promises that a deposit credits now. The note links to
  the exit app (`exitAppUrl` in `payments-client.json`, by default the exit
  app's README). For an issuer-controlled (CIP-113) token it adds that the exit
  still follows the issuer's own L1 rules.
- **Forced transfers** that moved the account's balance are listed in the
  activity column and on the explorer's account page, each with its issuer
  command, reason hash and proof, with a continuation to older ones. The
  explorer decodes issuer commands (`asset-payments.issuer`), KYC attestations
  and revocations (`asset-payments.kyc`) and the members' hold, resume and relax
  commands,
  and binds each issuer command to its issuer receipt. A command without a
  receipt did not authenticate and changed nothing.

Issuers compose and co-sign their commands with the
[issuer console](../issuer-console/README.md).

## Run it

You need Node 22 and npm.

```bash
cd examples/payments-client
npm ci --legacy-peer-deps
npm test                    # unit and component tests, including the Java intent vectors
npm run check               # tsc --noEmit
npm run build               # type-check and build into dist/
PAYMENTS_NODE_URL=http://localhost:7470 npm run dev   # http://localhost:5174
```

`--legacy-peer-deps` works around an npm 10 resolver error on this dependency
set; it changes no version. Set `PAYMENTS_CLIENT_PORT` to use another port than
5174.

The dev server proxies `/api` to `PAYMENTS_NODE_URL`, so the node needs no CORS
setup. Configuration lives in the deployed `public/payments-client.json`. A built
client reads the node and the DevKit SDK only from that file. Only the dev
server (`npm run dev`) honours the `node` and `devkit` URL parameters, because a
link that sets them could point the page at another node or load a script next
to the stored session keys.

| Key | URL parameter | Meaning |
|---|---|---|
| `nodeUrl` | `node` (dev server only) | Node API base. The default is `/api/v1` (proxied). |
| `chainId` | `chain` | Chain id. If empty, the first hosted payments chain is used. |
| `apiKey` | | Topic-scoped submit key, when the node requires one (`yano.app-chain.api.keys=key=asset-payments.intents`). It is sent only to `nodeUrl`'s origin, including on chain discovery, and never to a node a URL parameter chose. |
| `devkitWalletSdkUrl` | `devkit` (dev server only) | Loads Yaci DevKit's wallet SDK. Devnet only. |
| `explorerTxUrl` | | L1 explorer link template, with `{tx}` |
| `networkLabel` | | Display label only |
| `maxDepositFeeLovelace` | | The highest deposit fee the client lets a wallet sign. The default is `2000000`. |
| `exitAppUrl` | | Where a restricted holder learns to force a withdrawal or exit: the deployment's hosted exit app, or (empty) the exit app's README |
| `l1ApiUrl` | | A Blockfrost-compatible L1 API: the outputs at each vault address for exit-proof saving (`addresses/{address}/utxos`), and the anchor transaction for "Verified on L1" (`txs/{hash}/utxos`). Empty uses `nodeUrl`, which is the operator's node: set an independent API to authenticate roots. Pointing `l1ApiUrl` at the chain's own node makes that node the L1 source. |
| `anchorThreadUnit` | | The anchor thread token (policy id and asset name, hex). Needed for "Verified on L1". |
| `forcedInboxAddress`, `forcedInboxPolicyId` | | The forced-withdrawal inbox, so exit-proof saving includes the holder's pending forced requests. |

### Exit proofs (ADR-059 D8g §7)

Any connected wallet, registered or not, keeps the proofs its exits need (on
by default, **Turn off** on the dashboard), at each anchored root the node
reports, and in exit mode at the frozen root, kept for good:

- first the essential set: the exit leaf of every listed vault, the domain
  status leaf, the reserved claims paying the wallet's keys (found through the
  anchored claim index, each step proved), the deposits refundable to its keys
  and its pending forced requests;
- then, within 2,000 proofs, every other deposit-shaped output at each vault or
  lane where it holds value (another depositor's credited output may have to be
  accepted by proof before a balance exit).

Keys are derived in the client (`lib/keys.ts`, checked against the Java
derivations). Each proof is checked against the root before anything is kept.
A plan that could not be finished (outputs truncated, the claim scan bounded,
the cap reached) is shown **saved in part** and never replaces the last
complete set; **Retry** collects again at the same root. **Export** writes the
exit app's snapshot format (`mode: ANCHORED`). When the browser cannot keep a
set, it stays in memory and the panel says to export it.

### Devnet with Yaci DevKit

1. Start Yaci DevKit (`devkit start`, then `create-node` in the DevKit shell).
   Its built-in CIP-30 wallet runs at <http://localhost:10000/wallet> with
   pre-funded devnet accounts. Its SDK injects `window.cardano.yacidevkit`.
2. Build and unpack the JVM distribution, then start one Yano X node that
   follows DevKit's cardano-node and hosts an asset-payments chain:

   ```bash
   ./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true
   unzip distribution/jvm/build/distributions/yano-x-jvm-<version>.zip -d /tmp/payments
   DIST=/tmp/payments/yano-x-jvm-<version> RUN=/tmp/payments/run \
     examples/payments-client/e2e/devkit-node.sh start
   DIST=... RUN=... examples/payments-client/e2e/devkit-node.sh status
   ```

   The script copies DevKit's genesis files out of its container
   (`DEVKIT_CONTAINER`, `node1-yaci-cli-1` by default). It runs a single-member
   chain with an ADA vault and a display-only USDM vault. The vault script isn't
   deployed, so devnet ADA sent to the vault stays there. A payout observer id is
   configured but no observer runs, so withdrawals reserve and stay `RESERVED`.
   Paying them needs the full gateway deployment (`qa/harness/asset-gateway`).
3. Open
   `http://localhost:5174/?devkit=http://localhost:10000/wallet-sdk.js` on the dev
   server. For a built client, set `devkitWalletSdkUrl` in `payments-client.json`
   instead.
   The DevKit wallet uses its active account. To act as another account, switch
   accounts on the wallet page (or
   `PUT /api/v1/wallet/active-account {"accountId": "1"}`) and connect again.

### Yano Wallet

[Yano Wallet](https://devkit.yaci.xyz/yano-wallet) is a desktop wallet backed by
DevKit's Yaci Store. Its connector extension injects `window.cardano.yano`, and
the client lists it like any other CIP-30 wallet. Point the wallet at the same
DevKit, then open the client without the `devkit` parameter.

### Preview and preprod (later)

Run a node against the public network with a funded gateway deployment. Serve
the client from the same origin as the node's API, or set `nodeUrl` and allow
the client's origin in the node's CORS configuration. Eternl and Lace inject
`window.cardano.eternl` and `window.cardano.lace`.

## Tests

`npm test` runs the unit tests (vitest) and the component tests
(Testing Library with jsdom): the bech32 codec against the BIP-173 checksum and
segwit vectors; account ids, owner addresses (the CIP-19 enterprise and reward
vectors on both networks) and recipients, with wrong-network, checksum, case and
length refusals; recipient resolution; the intent encoder against the Java vectors,
deposit verification, the proof binding, session pruning, configuration,
payment request links and error texts; the intent pipeline refusing an intent
the node encodes differently or a prepared message that isn't the signed one;
the review sheet showing the decoded values in full (base units, asset id,
chain, genesis, and the recipient as address and account); the Send form's
recipient check; and the wallet picker's unsupported-wallet messages. For the
explorer: the message decoder on every intent kind from the Java vectors, a
deposit and a withdrawal captured from a devnet chain, payouts and governance;
malformed, oversized and deeply nested input; outcomes bound to the record
value; the row mapping; chain-response checks; routes; search parsing and
resolution; and component tests of the transaction row and the search box.
For asset controls (ADR-066): the pre-check's order and scope, the refusal codes,
the trust labels and authorities, the balance card, hold banner, forced-transfer
records and ledger panel, the Send form's block, and the explorer's decoding of
issuer commands, issuer receipts and forced-transfer records from vectors the
Java contracts produced
(`ledgers/asset-payments/ledger/src/test/resources/asset-payments/issuer-vectors-v1.json`,
asserted by `IssuerVectorsTest`, shared with the issuer console). The same file
carries the domain API's real answers for an issuer-paused, KYC-gated asset,
which the pre-check and KYC tests run against.

## End-to-end test

`e2e/payments.spec.ts` drives the client with the DevKit wallet. It covers
registering two accounts, the account card's bech32 account id and wallet
address, a 25 ADA deposit (`signTx`) credited by the observer, a mainnet account
id refused in **Send**, a transfer by account id and one by the recipient's
wallet address (resolved before the review, which shows both), a payment request
made by one account (with its bech32 id) and paid by the other, a
session (one payment without a wallet prompt, one refused with
`SESSION_LIMIT`, then a revoke), a withdrawal shown as reserved, verified
balance and receipt proofs, and the unsupported-wallet message. It skips itself
when DevKit or the node isn't reachable. Wait until the node has caught up with
DevKit's L1 tip before you run it (compare `GET /api/v1/node/tip` with DevKit's
tip); a node that is still syncing refuses deposits with `L1_TIP_UNKNOWN` or
credits them late.

```bash
npx playwright install chromium   # once
PAYMENTS_NODE_URL=http://localhost:7470 npm run test:e2e
PAYMENTS_NODE_URL=http://localhost:7470 npm run screenshots   # refreshes docs/screenshots
```

The screenshot run (`e2e/screenshots.spec.ts`) expects the E2E to have run
first, so DevKit accounts 0 and 1 are registered; it leaves account 2
unregistered for the onboarding screen.

`e2e/explorer.spec.ts` opens the Explorer without a wallet: it sees blocks and
transactions on the overview, opens a block and a transaction (raw body, receipt
proof verified), follows the signer to its account page (bech32 id with its hex,
owner address), opens an owner-signed transfer's signing key, and searches by
height, account id (bech32 and hex) and address. It also checks that an old hex
account link resolves to the bech32 one and that a mainnet account id is refused
in search and as a link. It needs some activity on the chain, so run
`payments.spec.ts` first on a fresh chain. It doesn't change the chain. To
refresh only the explorer screenshots:

```bash
PAYMENTS_NODE_URL=http://localhost:7470 npx playwright test e2e/explorer.spec.ts
PAYMENTS_NODE_URL=http://localhost:7470 npm run screenshots -- -g explorer
```

### Asset controls, against a mocked node

`e2e/mocked/controls.spec.ts` needs no chain, node or DevKit: it intercepts the
node API and injects a CIP-30 test wallet. It covers what a holder sees of
ADR-066 controls:

- a frozen account's badge and notice, with the note that deposits still credit
  and that forced withdrawal and exit stay available, and the link to the exit
  app;
- the asset's trust labels and its admin's and roles' M-of-N;
- a forced transfer in the activity;
- a send and a withdrawal blocked before signing (`ACCOUNT_FROZEN`);
- a members' hold that covers every asset (`ACCOUNT_HELD`);
- KYC status, a send blocked for missing KYC (`KYC_REQUIRED`), and a withdrawal
  of the same asset left open.

It also refreshes `docs/screenshots/controls-*.png`.

```bash
npm run test:e2e:mocked     # dev server on PAYMENTS_MOCKED_PORT (5199)
```

![A frozen account](docs/screenshots/controls-dashboard.png)

## Wallet compatibility

Every entry is **untested** until the interoperability track runs it. Record the
wallet version, the credential that signed (payment or stake key), and how
rejection, hardware and mobile behave.

| Wallet | Version | `signData` (payment key) | `signData` (stake key) | `signTx` deposit | User rejection | Hardware | Mobile | Status |
|---|---|---|---|---|---|---|---|---|
| Yaci DevKit wallet | 0.12.0 | swapped arguments (see below) | | | n/a | n/a | n/a | untested |
| Yano Wallet | | | | | | | | untested |
| Eternl | | | | | | | | untested |
| Lace | | | | | | | | untested |
| Yoroi | | | | | | | | untested |

Known quirk: Yaci DevKit 0.12.0's wallet backend (`/api/v1/wallet/sign-data`)
puts the payload in the protected `address` header and signs the address as the
payload. For the DevKit wallet (`window.cardano.yacidevkit`) only, the client
detects this from the wallet's own output, retries once with the arguments
swapped, and checks the result like any other signature. Any other mismatch is
refused, and nothing is submitted.

A wallet without `signData` gets an "Unsupported wallet" message. The client has
no weaker fallback. Script addresses and Byron addresses have no key a CIP-30
wallet signs with, so they can't own an account.

## Limits of this client

- **Trust model.** This reference client trusts its configured node for what it
  displays. It verifies proofs through that node's verifier (`proof/verify`)
  against that node's state root, so a check shows the node is consistent with
  itself, not that the root is the chain's. Signing is checked locally: the
  intent envelope and its id are encoded and cross-checked here, a deposit
  transaction is decoded and checked here before the wallet signs, and the
  deposit scope and `depositId` are recomputed here. It is not a trustless light
  client; for that, verify proofs with `sdk/proof-verifier` against a root you
  trust (for example the L1 anchor).
- Proofs: **Verify** fetches the native proof of the shown key at the view's
  committed height, from a route the client builds itself. It requires the
  proof's key, value, height and state root to be the view's, and asks the
  node's `proof/verify` route to verify it against the view's root. A proof at
  another height isn't verified. For an independent check, verify the proof
  yourself with `sdk/proof-verifier`, against a root you trust (for example the
  L1 anchor), rather than against the node that served it.
- The account view sums reserved amounts from up to 8 pages of 64 matching
  claims, at most 2,048 claims scanned per page. `reservedFrom.complete` says
  whether that covered every claim; the client labels an incomplete total
  "partial".
- Explorer: blocks and messages are the node's report. Only an outcome or
  balance whose **Verify** passed is checked, and only against the node's own
  verifier and state root (see the proofs item above). The account page finds
  transactions by scanning recent blocks, not through an index. The live list
  uses SSE, which can't send the API key header; with `apiKey` set on a node
  that requires it, the list falls back to polling.
- Activity lives in this browser tab's memory: a reload starts an empty feed
  (balances, sessions and withdrawals are read from the ledger again).
- A payment request is shown as a link to copy; the client doesn't draw QR
  codes (any QR generator can encode the link).
- No owner rotation UI. `ROTATE_OWNER` needs two wallets to sign the same
  envelope; the encoder and the API support it. After a rotation, connect the new
  owner's wallet, open **Account details** from the account menu and enter the
  account id under **Act for another account**. The client
  acts for it only if the account's committed owner is the connected credential.
