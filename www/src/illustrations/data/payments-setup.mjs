// Setting up an asset-payments chain and its Cardano gateway with the standard
// ceremony (ADR-056, ADR-072): a gateway plan goes into the draft, the lead pays
// the seed transaction, `seal` derives the gateway and `join` derives it again,
// then the lead anchors and deploys, every operator verifies on L1, and the
// owner and relayer take their roles. Facts come from the appchain-cli code.

const CLI = 'tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli';

const draft = {
  title: 'New',
  text: 'The coordinator creates the draft with one `custom-plugin` chain that runs `asset-payments`, and a '
    + 'gateway plan with `--gateway`: the vaults and the timeouts. Nobody types a script hash, a vault address or '
    + 'an observer setting; the gateway derives them.',
  command: './yano.sh appchain new paydemo --network devkit --chain pay=custom-plugin … --gateway pay.vaults=lovelace:ADA:6',
  wires: [{ from: 'coord', to: 'ops', label: 'send `paydemo.draft.yaml`' }],
  cards: { coord: { title: '`paydemo.draft.yaml`', detail: 'chain pay · asset-payments' } },
};

const request = {
  title: 'Request',
  text: 'Each operator creates their node directory and member key and writes a member card. The private key '
    + 'never leaves the node directory.',
  command: './yano.sh appchain request paydemo.draft.yaml',
  wires: [{ from: 'ops', to: 'coord', label: 'send `alice.member`, …' }],
  cards: { ops: { title: 'Key + member card', detail: 'one per operator' } },
};

const prepare = {
  title: 'Prepare',
  text: 'The lead pays the seed transaction on L1 from a new deployer wallet. Its outputs seed the gateway\'s '
    + 'one-shot scripts, so `gateway prepare` writes its id into the draft once it is stable.',
  command: './yano.sh appchain gateway prepare paydemo.draft.yaml',
  cards: { ops: { title: 'Seed transaction', detail: 'stable on L1', tone: 'ok' } },
};

const SEAL_CHECKS = [
  { label: 'Every setting is one this distribution knows', ok: true },
  { label: 'No secret, node-wide or connector setting is in the draft', ok: true },
  { label: 'Consensus settings are sealed; node-local ones go to every node.yaml', ok: true },
];

const seal = {
  title: 'Seal',
  text: 'With every card beside the draft, `seal` checks each setting and puts it in its place, and derives the '
    + 'gateway from the plan and the seed transaction: the domain, every script and address, and the observers. '
    + 'It prints the chain fingerprint and what it derived.',
  command: './yano.sh appchain seal paydemo.draft.yaml',
  checks: SEAL_CHECKS,
  wires: [{ from: 'coord', to: 'ops', label: 'send `paydemo.chain`' }],
  cards: { coord: { title: 'Sealed', detail: 'fingerprint a6eb-e2c2-…', tone: 'ok' } },
};

const join = {
  title: 'Join',
  text: 'After comparing the fingerprint, the key ids and the derived gateway on a call, each operator joins. '
    + '`join` derives the gateway again with its own distribution and refuses any difference, then writes '
    + '`config/consensus.yaml`, `config/node.yaml` and an empty `config/local.yaml`.',
  command: './yano.sh appchain join paydemo.chain',
  cards: { ops: { title: 'Joined', detail: 'config written', tone: 'ok' } },
};

const start = {
  title: 'Start',
  text: 'Each operator starts their node. It follows the Cardano chain from its start.',
  command: './yano.sh appchain start',
  wires: [{ from: 'ops', to: 'nodes', label: 'start' }],
  cards: { nodes: { title: 'Starting', detail: 'following L1', tone: 'pending' } },
};

const anchor = {
  title: 'Anchor',
  text: 'The lead turns anchoring on and bootstraps the anchor thread on L1. Members co-sign every anchor.',
  command: './yano.sh appchain anchor paydemo --chain pay',
  cards: { nodes: { title: 'Anchored', detail: 'anchor thread confirmed', tone: 'ok' } },
};

const deploy = {
  title: 'Deploy',
  text: 'The lead submits the exit-mode thread, the nullifier shards, the reference scripts and the vault floors, '
    + 'in a fixed order, and writes the deploy record. A journal makes a rerun resume without paying twice.',
  command: './yano.sh appchain gateway deploy paydemo --chain pay',
  cards: { ops: { title: 'Deployed', detail: 'deploy record written', tone: 'ok' } },
};

const verify = {
  title: 'Verify',
  text: 'Every operator checks each bootstrap transaction on L1 through their own node against the gateway their '
    + 'own `join` derived, and waits until every vault is ready on their ledger.',
  command: './yano.sh appchain gateway verify paydemo.pay.gateway.json',
  cards: { ops: { title: 'Verified', detail: 'every vault ready', tone: 'ok' } },
};

const roles = {
  title: 'Roles',
  text: 'carol becomes the settlement owner and bob the exit relayer, each with a fee wallet of their own; '
    + 'every node restarts so its settlement executor uses the reference scripts and its role.',
  command: './yano.sh appchain gateway role owner paydemo --chain pay',
  wires: [{ from: 'ops', to: 'nodes', label: 'restart' }],
  cards: { nodes: { title: 'Roles active', detail: 'owner carol · relayer bob', tone: 'ok' } },
};

const status = {
  title: 'Status',
  text: '`status` asks every member for the chain\'s height, root and identity, and the gateway\'s readiness, '
    + 'manifest digest and roles. Every member must show the gateway ready with the same digest.',
  command: './yano.sh appchain status paydemo',
  wires: [{ from: 'nodes', to: 'ops', label: 'gateway: ready' }],
  cards: { nodes: { title: 'Live', detail: 'one manifest digest', tone: 'final' } },
};

export default {
  id: 'payments-setup',
  type: 'steps',
  title: 'Set up a payments chain, step by step',
  intro: 'a coordinator and three operators (alice, bob and carol) set up the `paydemo` application with one '
    + '`asset-payments` chain, `pay`, and its Cardano gateway. The “What if” scenario shows a mistyped setting.',
  lanes: [
    { id: 'coord', label: 'Coordinator', note: 'defines the chain', kind: 'actor' },
    { id: 'ops', label: 'Operators', note: 'one machine each', kind: 'member' },
    { id: 'nodes', label: 'Member nodes', note: 'one per operator', kind: 'runtime' },
  ],
  scenarios: [
    { id: 'setup', label: 'Set up', steps: [draft, request, prepare, seal, join, start, anchor, deploy, verify, roles, status] },
    {
      id: 'typo',
      label: 'A mistyped setting',
      summary: '`seal` refuses a setting no node would read, so a typo never reaches a sealed chain.',
      steps: [{
        ...draft,
        text: 'Suppose the coordinator types `pay.block.min-intervl-ms=0` instead of `pay.block.min-interval-ms=0`.',
        cards: { coord: { title: '`paydemo.draft.yaml`', detail: 'one key mistyped', tone: 'pending' } },
      }, request, {
        ...seal,
        text: '`seal` refuses: the setting “is not a setting of this distribution, so no node would read it”, and '
          + 'it suggests the nearest known setting when one is close. The coordinator fixes the draft and seals '
          + 'again; the cards stay valid because the invite code did not change.',
        checks: [{ ...SEAL_CHECKS[0], ok: false, code: 'is not a setting of this distribution' },
          { ...SEAL_CHECKS[1], ok: null }, { ...SEAL_CHECKS[2], ok: null }],
        wires: [],
        cards: { coord: { title: 'Seal refused', detail: 'did you mean …?', tone: 'fail' } },
      }],
    },
  ],
  legend: [
    ['actor', 'coordinator'],
    ['member', 'operators'],
    ['runtime', 'their nodes'],
  ],
  sources: [
    { repo: 'yano-x', path: `${CLI}/SealCommand.java`,
      anchors: ['" setting of this distribution, so no node would read it"', '"; did you mean " + near + "?"',
        'case NODE_LOCAL ->', 'case CONSENSUS ->', 'is a secret;',
        'to the whole node, not one chain; each operator sets yano.app-chain.'] },
    { repo: 'yano-x', path: `${CLI}/NodeConfig.java`,
      anchors: ['node.path("config", "consensus.yaml")', 'node.path("config", "node.yaml")',
        'config/local.yaml changes sealed consensus settings: ', 'chain.nodeSettings().forEach('] },
    { repo: 'yano-x', path: 'docs/appchain/deployment/payments-chain.md',
      anchors: ['--gateway pay.vaults=lovelace:ADA:6', 'appchain gateway prepare paydemo.draft.yaml',
        'appchain gateway deploy paydemo --chain pay', 'appchain gateway verify paydemo.pay.gateway.json',
        'appchain gateway role owner paydemo --chain pay', 'gateway: ready  manifest'] },
    { repo: 'yano-x', path: 'docs/appchain/deployment/configure.md',
      anchors: ['choose the `custom-plugin` recipe', 'On a devnet the **lead starts first**'] },
  ],
};
