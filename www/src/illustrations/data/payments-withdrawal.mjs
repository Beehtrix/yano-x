// A withdrawal from an asset-payments ledger (ADR-059 D7, D8, D8g): the
// settled path, the exit a user can take when no operator pays, and exit
// mode when the operators stop. Facts follow the asset-gateway runtime plugin
// README, the payments client README and the DevKit demo; see `sources`.

const GW = 'capabilities/asset-gateway-cardano/README.md';
const CLIENT = 'examples/payments-client/README.md';
const LEDGER = 'ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger';

const request = {
  title: 'Request',
  text: 'The user asks to withdraw an amount to a Cardano address. The wallet signs the withdraw intent with '
    + '`signData`, and the client submits it through a member\'s node.',
  wires: [{ from: 'user', to: 'nodes', label: 'signed withdraw intent' }],
  cards: { user: { title: 'Withdraw', detail: 'amount → address' } },
};

const reserve = {
  title: 'Reserve',
  text: 'The ledger moves the amount from available to reserved and records a claim: `RESERVED`. The claim '
    + 'joins a settlement batch, which the client shows as `SETTLING`.',
  cards: { nodes: { title: 'Claim RESERVED', detail: 'in a settlement batch', tone: 'pending' } },
};

const settle = {
  title: 'Settle',
  text: 'Once the reserving block is anchored, the settlement owner builds a `Settle` transaction that pays the '
    + 'claim from the vault. Every member checks the body against its own state before it co-signs; the owner '
    + 'submits it with a threshold of signatures.',
  wires: [{ from: 'owner', to: 'l1', label: 'co-signed Settle' }],
  cards: { owner: { title: 'Settle submitted', detail: 'threshold co-signed' } },
};

const paid = {
  title: 'Paid',
  text: 'The payout observer sees the payout on L1 and the ledger records the claim `PAID`, with the L1 '
    + 'transaction id. Only the observer sets `PAID`.',
  wires: [{ from: 'l1', to: 'nodes', label: 'payout observed' }],
  cards: { nodes: { title: 'Claim PAID', detail: 'L1 payout tx', tone: 'final' } },
};

const wait = {
  title: 'Wait',
  text: 'Suppose no settlement comes. The claim stays `RESERVED` in an anchored root. After the exit delay '
    + '(`exit-delay-ms`, 24 hours by default, 6 hours to 30 days), the claim is eligible for an exit.',
  cards: { nodes: { title: 'Claim RESERVED', detail: 'exit delay running', tone: 'pending' } },
};

const exitClaim = {
  title: 'Exit',
  text: 'Anyone pays the claim by proof: an `Exit` transaction proves the claim against the anchored root, and '
    + 'the vault script checks that proof on chain. An exit relayer does this automatically; the exit app lets '
    + 'the user do it with no operator.',
  wires: [{ from: 'user', to: 'l1', label: 'Exit by proof' }],
  cards: { l1: { title: 'Paid by the script', detail: 'no operator signed', tone: 'final' } },
};

const forced = {
  title: 'Forced request',
  text: 'Suppose the operators stop. The user posts a forced withdrawal request to the inbox on L1, funded and '
    + 'signed by their own key. The ledger must record it before its deadline (`forced-deadline-ms`, 72 hours '
    + 'by default).',
  wires: [{ from: 'user', to: 'l1', label: 'forced request' }],
  cards: { l1: { title: 'In the inbox', detail: 'deadline running', tone: 'pending' } },
};

const exitMode = {
  title: 'Exit mode',
  text: 'The deadline passes with no record, so anyone can put the deployment into exit mode on L1. A stale '
    + 'anchor past its heartbeat timeout, or a pause longer than allowed, does the same. The last anchored root '
    + 'is frozen.',
  wires: [{ from: 'user', to: 'l1', label: 'enter exit mode' }],
  cards: { nodes: { title: 'Stopped', detail: 'root frozen on L1', tone: 'fail' } },
};

const balanceExit = {
  title: 'Balance exit',
  text: 'The user withdraws their whole balance by proof against the frozen root, signing with their own key. '
    + 'The proofs come from a snapshot they saved earlier or from published state; no operator is needed.',
  wires: [{ from: 'user', to: 'l1', label: 'balance exit' }],
  cards: { user: { title: 'Funds back on L1', detail: 'own key, own fee', tone: 'final' } },
};

export default {
  id: 'payments-withdrawal',
  type: 'steps',
  title: 'Withdraw, with or without the operators',
  intro: 'a user withdraws from a payments ledger. The first scenario is the normal path. The others show the '
    + 'ways out that need no operator.',
  lanes: [
    { id: 'user', label: 'Wallet + client', note: 'or the exit app', kind: 'client' },
    { id: 'nodes', label: 'Member nodes', note: 'the payments ledger', kind: 'member' },
    { id: 'owner', label: 'Settlement owner', note: 'one member', kind: 'runtime' },
    { id: 'l1', label: 'Cardano L1', note: 'vaults and inbox', kind: 'cardano' },
  ],
  scenarios: [
    { id: 'settled', label: 'Settled', steps: [request, reserve, settle, paid] },
    {
      id: 'exit',
      label: 'No settlement',
      summary: 'A reserved claim can always be paid by proof after the exit delay.',
      steps: [request, reserve, wait, exitClaim],
    },
    {
      id: 'exit-mode',
      label: 'Operators stop',
      summary: 'With every operator gone, users still get their balances out on L1.',
      steps: [forced, exitMode, balanceExit],
    },
  ],
  legend: [
    ['client', 'user'],
    ['member', 'members'],
    ['runtime', 'settlement owner'],
    ['cardano', 'Cardano L1'],
  ],
  sources: [
    { repo: 'yano-x', path: GW,
      anchors: ['exactly one node, `owner=true`, builds, collects signatures and submits',
        'which signs a `Settle` only after its own body check',
        'with the anchored status leaf\'s delay of 6 h to 30 d',
        '`forced-deadline-ms` (72 h each by default)', 'Trigger (a): the live anchor\'s',
        'Trigger (c): the domain status leaf', '`balance-exit <lane> <user> [holderAccountId]`',
        'The requester alone funds and signs a request'] },
    { repo: 'yano-x', path: CLIENT,
      anchors: ['`RESERVED` -> `SETTLING` -> `PAID`', '`PAID` is set only by the payout',
        '`SETTLING` means the claim is in a settlement batch'] },
    { repo: 'yano-x', path: `${LEDGER}/AssetPaymentsSettings.java`,
      anchors: ['exit-delay-ms (86400000)'] },
    { repo: 'yano-x', path: 'examples/exit-app/README.md',
      anchors: ['The exit app keeps working when every operator node is gone.'] },
  ],
};
