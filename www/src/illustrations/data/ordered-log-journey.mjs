// One event through the built-in ordered-log machine, ending at its block's
// entry and the message proof. Facts follow Yano X's OrderedLogStateMachine,
// the per-block entry (FinalizedBlockMessageRootIndex, BlockEntryKernel) and
// the submission path.

const ENTRY = '`[1, messagesRoot, messageCount, …]`';
const MESSAGES = 'http://127.0.0.1:$PORT/api/v1/app-chain/chains/orders/messages';

const submit = {
  title: 'Submit',
  text: 'Your application posts a topic and a body to one member. The member checks framework limits, signs the '
    + 'envelope with its member key, pools it and answers **202** with a message id.',
  command: 'PORT=$(jq -r .httpPort appchain-try/bob/yano-node/node.json)\n'
    + `MESSAGE_ID=$(curl -sS -X POST ${MESSAGES} \\\n`
    + '  -H \'Content-Type: application/json\' \\\n'
    + '  -d \'{"topic":"order-created","body":"order A-1001 created"}\' | jq -r .messageId)',
  wires: [{ from: 'app', to: 'member', label: 'POST `{topic, body}`' }],
  cards: { member: { title: '202', detail: 'message id, not final yet' } },
};

const certify = {
  title: 'Order and certify',
  text: 'The leader puts the message in a block, every member re-executes it, and a threshold of members certifies '
    + 'the block. Only then is the message final.',
  wires: [{ from: 'member', to: 'log', label: 'final block h' }],
  cards: { member: null, log: { title: 'Block h', detail: 'final' } },
};

const record = {
  title: 'Commit the block',
  text: '`ordered-log` writes nothing. The framework writes one entry per block, under a key made of a reserved '
    + 'prefix and the height, committing the block\'s messages root and message count. The machine never decodes '
    + 'the body and never rejects a message for business reasons.',
  state: {
    caption: 'chain state',
    columns: ['Key', 'Value'],
    rows: [
      ['`"~yano/finalized-block-messages/v1/block/" ‖ u64be(h)`', ENTRY],
    ],
    highlight: [0],
  },
  cards: { log: { title: 'Entry written', detail: 'messages root and count of block h', tone: 'final' } },
};

const find = {
  title: 'Find the message',
  text: 'A lookup by id returns **404** until the message is final, then its height, index, topic, sender and body.',
  command: `curl -sf ${MESSAGES}/$MESSAGE_ID`,
  wires: [{ from: 'log', to: 'app', label: 'height, index, bodyHex' }],
  cards: { app: { title: 'Final at h', detail: 'position known', tone: 'final' } },
};

const prove = {
  title: 'Prove it',
  text: 'The message\'s path folds to its block\'s `messagesRoot`, and the typed proof subject '
    + '`finalized-block-messages-v1` at that height proves the block\'s entry, with that root, under the returned '
    + 'state root. Check that root against evidence you trust.',
  command: `curl -sS ${MESSAGES}/$MESSAGE_ID/proof-package`,
  wires: [{ from: 'log', to: 'verifier', label: 'path + entry: `PRESENT`' }],
  cards: { verifier: { title: 'Final at h', detail: 'position i of block h', tone: 'ok' } },
};

export default {
  id: 'ordered-log-journey',
  type: 'steps',
  title: 'An event through ordered-log',
  intro: 'one order event on the `orders` chain that `./yano.sh appchain try` sets up, from the HTTP call to a proof '
    + 'of where it was finalized. The '
    + 'full consensus round is in “Life of a message”.',
  lanes: [
    { id: 'app', label: 'Your application', kind: 'client' },
    { id: 'member', label: 'Receiving member', note: 'bob\'s node', kind: 'member' },
    { id: 'log', label: 'ordered-log', note: 'on every member', kind: 'core' },
    { id: 'verifier', label: 'Verifier', note: 'reads proofs', kind: 'client' },
  ],
  scenarios: [
    { id: 'event', label: 'One event', steps: [submit, certify, record, find, prove] },
    {
      id: 'twice',
      label: 'The same payload twice',
      summary: 'Identical bytes submitted twice are two messages.',
      steps: [submit, {
        title: 'Submit again',
        text: 'Each envelope carries its own sender sequence and expiry, so the second submission gets a different '
          + 'message id and, once final, its own position in a block. Deduplicating business events is your '
          + 'application’s job.',
        wires: [{ from: 'app', to: 'member', label: 'same `{topic, body}`' }],
        state: {
          caption: 'block messages',
          columns: ['Position', 'Message'],
          rows: [['block h, index i', 'id 1'], ['block h′, index j', 'id 2']],
          highlight: [1],
        },
        cards: { member: { title: '202', detail: 'a second message id' } },
      }],
    },
    {
      id: 'reserved',
      label: 'A reserved topic',
      summary: 'Topics that start with `~` belong to the framework.',
      steps: [{
        title: 'Submit',
        text: 'Your application posts to topic `~orders`.',
        wires: [{ from: 'app', to: 'member', label: 'POST `{topic: "~orders"}`' }],
      }, {
        title: 'Refused at ingress',
        text: 'The member refuses the topic before signing, with **400**. This is a framework rule; `ordered-log` '
          + 'itself has no admission rules.',
        wires: [{ from: 'member', to: 'app', label: '400', tone: 'fail' }],
        checks: [
          { label: 'Body is not empty and within `max-message-bytes`', ok: true },
          { label: 'Topic does not start with `~`', ok: false, code: '400' },
        ],
        cards: { member: { title: 'Refused', detail: 'reserved topic', tone: 'fail' } },
      }],
    },
  ],
  legend: [
    ['client', 'your application or verifier'],
    ['member', 'member node'],
    ['core', 'deterministic state machine'],
    ['final', 'final'],
    ['fail', 'refused'],
  ],
  sources: [
    { repo: 'yano-x', path: 'tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/TryCommand.java',
      anchors: ['"orders=" + LOG_RECIPE', 'private static final String LOG_RECIPE = "audit-log";'] },
    { repo: 'yano-x', path: 'tooling/devtools/src/main/resources/appchain-dx/v1alpha1/appchain-recipe-catalog.json',
      anchors: ['"id": "audit-log"', '"state:ordered-log"'] },
    { repo: 'yano-x', path: 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/OrderedLogStateMachine.java',
      anchors: ['ID = "ordered-log"', '// Nothing to write: the per-block entry is the ordered log\'s whole authenticated state.'] },
    { repo: 'yano-x', path: 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/BlockEntryKernel.java',
      anchors: ['byte[] key = FinalizedBlockMessageRootIndex.blockKey(block.height());', 'state.put(key, entry.canonicalBytes());'] },
    { repo: 'yano-x', path: 'framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/transition/FinalizedBlockMessageRootIndex.java',
      anchors: ['LOGICAL_NAMESPACE = "~yano/finalized-block-messages/v1/"', 'KEY_PREFIX = LOGICAL_NAMESPACE + "block/"'] },
    { repo: 'yano-x', path: 'framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/transition/FinalizedBlockMessagesProofSubjectProvider.java',
      anchors: ['new ProofSubjectDescriptorV1.Coordinate("height"', '"messages-root-equals"'] },
    { repo: 'yano-x', path: 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppLedgerRuntime.java',
      anchors: ['"Topics starting with \'~\' are reserved for the framework"', 'throw new IllegalArgumentException("body must not be empty");'] },
    { repo: 'yano-x', path: 'framework/rest/src/main/java/org/yanoproject/x/framework/rest/AppChainResource.java',
      anchors: ['@Path("proof-subjects/{subjectId}/proof")', '@Path("messages/{messageIdHex}/proof-package")',
        '"No finalized message with id "'] },
    { repo: 'yano-x', path: 'docs/appchain/state-machines/ordered-log.md',
      anchors: ['Submitting the same bytes twice creates two messages with two ids.'] },
  ],
};
