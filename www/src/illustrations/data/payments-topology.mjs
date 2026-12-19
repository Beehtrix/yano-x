// What an asset-payments deployment is made of (ADR-059, ADR-065): three
// members with a threshold of 2, the roles members take on L1, the vaults and
// threads on Cardano, and the clients. Roles follow the DevKit gateway demo
// topology and the asset-gateway-cardano runtime plugin; see `sources`.

const GW = 'capabilities/asset-gateway-cardano/README.md';

export default {
  id: 'payments-topology',
  type: 'diagram',
  title: 'A payments ledger and what surrounds it',
  tag: 'Structure',
  hint: 'Select a part to see what it does.',
  caption: 'Three members run the ledger and two of them sign every block. One member also anchors the ledger\'s '
    + 'root on Cardano, one settles withdrawals, and any member can relay exits. Users sign their own intents '
    + 'with their Cardano wallets; their funds sit in vault scripts on L1.',
  zones: [
    { id: 'ledger', kind: 'core', label: 'App ledger · 2 of 3 sign each block', contains: ['a', 'b', 'c'] },
  ],
  blocks: [
    {
      id: 'wallets', label: 'Users\' wallets', sub: 'payments client', kind: 'client',
      detail: 'A user signs every action with their own Cardano wallet (CIP-30 `signData` for an intent, '
        + '`signTx` for a deposit). The payments client submits the signed intent through any member\'s node. '
        + 'No user key is held by an operator.',
    },
    {
      id: 'exitapp', label: 'Exit app', sub: 'anyone can host it', kind: 'client',
      detail: 'Builds a user\'s exit transactions from L1 and from proofs saved earlier or published by the '
        + 'stores; the user\'s wallet signs them and they go to L1. It holds no key and keeps working when every '
        + 'operator node is gone.',
    },
    {
      id: 'a', label: 'Member A', sub: 'proposer, anchor leader', kind: 'leader',
      detail: 'Proposes blocks and writes the ledger\'s height and state root to the anchor thread on Cardano '
        + '(script anchoring). Deposits are accepted, and withdrawals settled, only at an anchored height.',
    },
    {
      id: 'b', label: 'Member B', sub: 'member, exit relayer', kind: 'member',
      detail: 'Re-executes and signs blocks. As the exit relayer (`gateway role relayer`) it pays claims that became '
        + '`EXIT_ELIGIBLE` by a proof `Exit`, and submits proved `Accept`s while the owner is down.',
    },
    {
      id: 'c', label: 'Member C', sub: 'member, settlement owner', kind: 'member',
      detail: 'Re-executes and signs blocks. As the settlement owner (`gateway role owner`) it builds the `Accept` and '
        + '`Settle` transactions, collects the other members\' signatures and submits them. Every member checks '
        + 'a body before it co-signs.',
    },
    {
      id: 'l1', label: 'Cardano L1', sub: 'vaults, anchor thread,\nforced inbox', kind: 'cardano',
      detail: 'The vault scripts hold users\' deposits. The anchor thread carries the latest certified root, and '
        + 'the forced-withdrawal inbox lets a user ask for a withdrawal on L1 itself. Every member reads L1 and '
        + 'credits a deposit only after it is stable.',
    },
    {
      id: 'stores', label: 'Independent stores', sub: 'published DA mode', kind: 'external',
      detail: 'Optional. In the `published` data-availability mode the ledger\'s state is published to stores '
        + 'the operators do not control, so a user\'s exit proofs stay available without them.',
    },
  ],
  edges: [
    { from: 'wallets', to: 'a', label: 'signed intents' },
    { from: 'wallets', to: 'l1', label: 'deposits' },
    { from: 'a', to: 'l1', label: 'anchor' },
    { from: 'b', to: 'l1', label: 'Exit' },
    { from: 'c', to: 'l1', label: 'Settle' },
    { from: 'ledger', to: 'stores' },
    { from: 'stores', to: 'exitapp', label: 'proofs', style: 'dashed' },
    { from: 'exitapp', to: 'l1', label: 'user exits' },
  ],
  layouts: {
    wide: {
      width: 760,
      height: 344,
      zones: {
        ledger: [216, 20, 280, 280],
      },
      blocks: {
        wallets: [16, 52, 176, 60],
        exitapp: [16, 224, 176, 60],
        a: [232, 52, 248, 64],
        b: [232, 132, 248, 64],
        c: [232, 212, 248, 64],
        l1: [568, 52, 176, 80],
        stores: [568, 224, 176, 60],
      },
      edges: {
        'wallets->a': { fromSide: 'r', toSide: 'l', fromAt: [192, 84], toAt: [232, 84], label: false },
        'wallets->l1': { fromSide: 't', toSide: 't', fromAt: [104, 52], toAt: [656, 52],
          via: [[104, 8], [656, 8]], labelAt: [376, 8] },
        'a->l1': { fromSide: 'r', toSide: 'l', fromAt: [480, 72], toAt: [568, 72], labelAt: [524, 62] },
        'b->l1': { fromSide: 'r', toSide: 'l', fromAt: [480, 164], toAt: [568, 100],
          via: [[520, 164], [520, 100]], labelAt: [500, 154] },
        'c->l1': { fromSide: 'r', toSide: 'l', fromAt: [480, 244], toAt: [568, 120],
          via: [[544, 244], [544, 120]], labelAt: [512, 234] },
        'ledger->stores': { fromSide: 'r', toSide: 'l', fromAt: [496, 256], toAt: [568, 256] },
        'stores->exitapp': { fromSide: 'b', toSide: 'b', fromAt: [656, 284], toAt: [104, 284],
          via: [[656, 308], [104, 308]], labelAt: [300, 308] },
        'exitapp->l1': { fromSide: 'b', toSide: 'r', fromAt: [48, 284], toAt: [744, 92],
          via: [[48, 330], [752, 330], [752, 92]], labelAt: [520, 330] },
      },
    },
  },
  legend: [
    ['client', 'users\' side'],
    ['leader', 'proposer and anchor leader'],
    ['member', 'member'],
    ['cardano', 'Cardano L1'],
    ['external', 'optional, independent'],
  ],
  sources: [
    { repo: 'yano-x', path: 'qa/harness/asset-gateway/DEVKIT_DEMO.md',
      anchors: ['the lead: `gateway prepare`, `anchor`, `gateway deploy`', 'member and exit relayer (`gateway role relayer`)',
        'member and settlement owner (`gateway role owner`): it builds `Accept` and `Settle`',
        'The threshold is 2 of 3',
        'Deposits are accepted, and withdrawals settled, only at an anchored height.'] },
    { repo: 'yano-x', path: GW,
      anchors: ['exactly one node, `owner=true`, builds, collects signatures and submits',
        'A node with `exit-relayer.enabled` pays `EXIT_ELIGIBLE` claims by proof `Exit` (D9)',
        'A relaying non-owner also submits proved `Accept`s'] },
    { repo: 'yano-x', path: 'examples/exit-app/README.md',
      anchors: ['The exit app keeps working when every operator node is gone.',
        'It holds no key and signs nothing.'] },
    { repo: 'yano-x', path: 'examples/payments-client/README.md',
      anchors: ['It uses only standard CIP-30 calls',
        'L1 transaction to the vault, credited by the deposit observer'] },
  ],
};
