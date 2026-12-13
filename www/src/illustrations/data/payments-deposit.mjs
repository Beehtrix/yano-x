// A user registers an account and deposits from L1 into an asset-payments
// ledger, then pays another account (ADR-059 D13, D14). Routes and checks
// follow the payments reference client and the payments domain API.

const CLIENT = 'examples/payments-client/README.md';

const register = {
  title: 'Register',
  text: 'The user connects a CIP-30 wallet to the payments client and registers: the wallet signs a register '
    + 'intent with `signData`, and the client submits it through a member\'s node. No L1 transaction, no fee. '
    + 'The account id is derived from the wallet\'s key.',
  wires: [{ from: 'user', to: 'nodes', label: 'signed register intent' }],
  cards: { nodes: { title: 'Account registered', detail: 'receipt ACCEPTED', tone: 'ok' } },
};

const instructions = {
  title: 'Build',
  text: 'For a deposit, the client asks the domain API for the vault address and exact datum '
    + '(`deposit-instructions`) and for an unsigned transaction built from the wallet\'s own UTxOs '
    + '(`deposits/build`). It decodes that transaction itself and refuses it unless it pays exactly the vault '
    + 'it read at startup, with the datum it computed.',
  wires: [{ from: 'nodes', to: 'user', label: 'unsigned deposit tx' }],
  cards: { user: { title: 'Checked locally', detail: 'vault, datum, change', tone: 'ok' } },
};

const sign = {
  title: 'Sign and submit',
  text: 'The wallet signs the transaction with `signTx` and submits it to Cardano. The deposit now sits at the '
    + 'vault script, with the user\'s account as its beneficiary.',
  wires: [{ from: 'user', to: 'l1', label: 'deposit to the vault' }],
  cards: { l1: { title: 'In a block', detail: 'not yet stable', tone: 'pending' } },
};

const observe = {
  title: 'Observe',
  text: 'Every member reads L1. Once the L1 block is deep enough to be stable (`l1.stability-depth`), the '
    + 'proposer includes the deposit observation in an app block, and every member re-derives it from its own L1 '
    + 'view before it votes.',
  wires: [{ from: 'l1', to: 'nodes', label: 'stable deposit' }],
  cards: { nodes: { title: 'Observation finalized', detail: 'every member checked it' } },
};

const credited = {
  title: 'Credited',
  text: 'The ledger credits the account. The deposit\'s record reads `CREDITED` and the balance is available, '
    + 'each with a proof against the certified state root.',
  wires: [{ from: 'nodes', to: 'user', label: 'CREDITED + proof' }],
  cards: { nodes: { title: 'Balance available', detail: 'CREDITED', tone: 'final' } },
};

const transfer = {
  title: 'Transfer',
  text: 'To pay another account, the wallet signs a transfer intent (or a session key signs it within its '
    + 'limits). Once the block is final, the receipt reads `ACCEPTED`, or `REJECTED` with a reason.',
  wires: [{ from: 'user', to: 'nodes', label: 'signed transfer intent' }],
  cards: { nodes: { title: 'Final', detail: 'receipt ACCEPTED', tone: 'final' } },
};

export default {
  id: 'payments-deposit',
  type: 'steps',
  title: 'Register, deposit and pay',
  intro: 'a user with a Cardano wallet joins a payments ledger, moves ADA in from L1, and pays another account. '
    + 'Every step the user signs happens in their own wallet.',
  lanes: [
    { id: 'user', label: 'Wallet + client', note: 'the user\'s side', kind: 'client' },
    { id: 'nodes', label: 'Member nodes', note: 'the payments ledger', kind: 'member' },
    { id: 'l1', label: 'Cardano L1', note: 'vault scripts', kind: 'cardano' },
  ],
  scenarios: [
    { id: 'deposit', label: 'Deposit and pay', steps: [register, instructions, sign, observe, credited, transfer] },
    {
      id: 'unregistered',
      label: 'Not registered yet',
      summary: 'A deposit needs a registered beneficiary, so nothing is sent to L1 first.',
      steps: [{
        ...instructions,
        text: 'A wallet that has not registered asks for deposit instructions. The domain API refuses while the '
          + 'beneficiary is unregistered, so no transaction is built and nothing reaches L1.',
        wires: [],
        cards: { user: { title: 'Refused', detail: 'register first', tone: 'fail' } },
      }, register],
    },
  ],
  legend: [
    ['client', 'user'],
    ['member', 'members'],
    ['cardano', 'Cardano L1'],
  ],
  sources: [
    { repo: 'yano-x', path: CLIENT,
      anchors: ['| Register | CIP-30 `signData` (CIP-8) |', '| Deposit | CIP-30 `signTx`, then `submitTx` |',
        'L1 transaction to the vault, credited by the deposit observer',
        'exactly one output pays the vault address from the vault registry the client',
        'Refused while the beneficiary is unregistered.', '`POST deposits/build`',
        'A receipt is `ACCEPTED` or `REJECTED` with a reason'] },
    { repo: 'yano-x', path: 'docs/APP_CHAIN_CONSENSUS_GUIDE.md',
      anchors: ['observation message re-derives from the node\'s own L1'] },
  ],
};
