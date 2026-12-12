# 4. Java integration

[Previous: Approval workflows](03-approval-workflows.md) ·
[Learning path](README.md) · [Next: Operations and upgrades](05-operations-and-upgrades.md)

A Java application submits ordinary commands to a deployed component's ingress
topic. The committed binding program decides which follow-up commands run.
Your application does not need to instantiate a composite engine or implement
the same workflow again in Java.

These examples target the current experimental binding APIs. Use the client
version that matches your Yano X distribution, as described below; do not infer
availability from an older SDK or copy a version number from another example.
Declarative bindings, admission rules and typed views need plugin API level 12
with the ADR-031.3 and ADR-031.4 host contract. The Yano host inside the Yano X
distribution provides it; see the [learning path](README.md).

## Separate command use from binding authoring

There are two different jobs:

| Job | Application developer uses | Result |
|---|---|---|
| Author the workflow | YAML, `appchain bindings`, explicit catalog/context | Reviewed IR and a pinned deployment profile |
| Use the deployed workflow | `AppChainClient` and public command codecs | Source message ID, committed receipt, state/proofs |

Changing a Java request's business data does not change the workflow. Changing
YAML does not update a running node. Keep those release procedures separate;
see [operations and upgrades](05-operations-and-upgrades.md).

The examples below need a deployed registry-to-audit workflow from
[conditions and mappings](02-conditions-and-mappings.md), or the `reviews`/`audit`
workflow from [approval workflows](03-approval-workflows.md). The offline fixture
files themselves do not deploy either workflow.

## Deploy the workflow on a local devnet

Run these from the top-level directory of the extracted Yano X distribution.
They play every role of a real setup on one machine: a coordinator creates the
application from the shipped registry-to-audit document, three operators
(alice, bob and carol) each make a node key and a member card in their own node
directory, the coordinator seals the cards into one `workflow.chain` file, and
each operator joins and starts. The nodes listen on HTTP ports 7370–7372. Each
private key stays in its own node directory's owner-only `secrets/`; only the
public keys travel in the member cards.

```bash
unset YANO_HOME
mkdir -p ../workflow/coordinator
./yano.sh appchain new workflow --network devnet --operators alice,bob,carol \
  --chain records-audit=bindings:examples/bindings/registry-to-audit.yaml \
  --output ../workflow/coordinator --yes

./yano.sh appchain request ../workflow/coordinator/workflow.draft.yaml --name alice \
  --host 127.0.0.1 --node-port 13637 --http-port 7370 \
  --node-dir ../workflow/alice/yano-node --output ../workflow/coordinator --yes
./yano.sh appchain request ../workflow/coordinator/workflow.draft.yaml --name bob \
  --host 127.0.0.1 --node-port 13638 --http-port 7371 \
  --node-dir ../workflow/bob/yano-node --output ../workflow/coordinator --yes
./yano.sh appchain request ../workflow/coordinator/workflow.draft.yaml --name carol \
  --host 127.0.0.1 --node-port 13639 --http-port 7372 \
  --node-dir ../workflow/carol/yano-node --output ../workflow/coordinator --yes

./yano.sh appchain seal ../workflow/coordinator/workflow.draft.yaml
```

`seal` compiles the binding document against the bundles in `plugins/`, copies
it into `workflow.chain` and prints the chain fingerprint and each member's key
id. Each operator then joins, confirming that fingerprint when asked, and
starts. Start alice first: she is the lead and produces the local Cardano devnet
that the other two follow.

```bash
for op in alice bob carol; do
  ./yano.sh appchain join ../workflow/coordinator/workflow.chain \
    --node-dir ../workflow/$op/yano-node
done
for op in alice bob carol; do
  ./yano.sh appchain start --node-dir ../workflow/$op/yano-node
done
./yano.sh appchain status --node-dir ../workflow/bob/yano-node --wait live --timeout 180
```

> **✓ You should see** `✓ Sealed .../workflow.chain` with three members and the
> chain `records-audit` (`declarative-composite`), then a status line
> `Draft ─ Members ─ Sealed ─ Starting ─ [Live]` with `members online 3/3` and
> `members agree` for `records-audit`. The node API is
> `http://127.0.0.1:7370/api/v1` and the chain ID is `records-audit`.

Reads and submissions on these nodes need no API key; each node's key for
privileged admin routes is in its node directory's `secrets/api.key`. These are
disposable local devnet keys;
never reuse them. Stop each node with
`./yano.sh appchain stop --node-dir ../workflow/<operator>/yano-node`. For the
approval workflow, repeat the steps with
`examples/bindings/approval-to-audit.yaml`, a new application name and output
directory, and free ports. Real operators run the same commands on their own
machines; see [set up an application](../deployment/configure.md).

## Add the public client dependency

Create a separate Java 25 application in a new directory, outside the
distribution. It needs two files. `settings.gradle` names the project:

```groovy
rootProject.name = 'workflow-client'
```

`build.gradle` selects an explicit version supplied through
`-PyanoXVersion=...` or your application's `gradle.properties`:

```groovy
plugins {
    id 'application'
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
    // BloxBean's copy of each release, for a release that skipped Maven Central.
    maven { url = uri('https://repo.bloxbean.org/maven/releases') }
    // Only when yanoXVersion ends in -SNAPSHOT.
    maven { url = uri('https://repo.bloxbean.org/maven/snapshots') }
}

def yanoXVersion = providers.gradleProperty('yanoXVersion').get()

dependencies {
    implementation "org.yanoproject.x:yano-x-client:${yanoXVersion}"
}

application {
    mainClass = 'WorkflowClient'
}
```

Set `YANO_X_VERSION` to the exact Yano X version of your distribution. Read
it from the distribution's manifest rather than from the ZIP file name, which
can differ (a snapshot or locally built ZIP does not carry `-SNAPSHOT` in its
name). In the distribution's top-level directory:

```bash
YANO_X_VERSION=$(jq -r .version yano-x-distribution-v1.json)
echo "$YANO_X_VERSION"
```

A release prints a plain version such as `0.1.0-pre3`; the latest release is
listed under [Versions](https://yano-x.io/reference/modules/#versions). A
release version resolves from Maven Central or the BloxBean release
repository.

A version ending in `-SNAPSHOT` comes from a snapshot or locally built
distribution, which is for internal testing only. The snapshot repository
serves the newest snapshot of the version, which may be newer than your
distribution, and a distribution you built yourself, for example
`yano-x-jvm-0.1.0-pre4.zip` with version `0.1.0-pre4-SNAPSHOT`, is published
nowhere. In that case publish the client to Maven Local from the same Yano X
source checkout and add `mavenLocal()` to the repositories:

```bash
./gradlew :sdk:client:publishToMavenLocal \
  :state-machines:stdlib-contracts:publishToMavenLocal \
  :composition:contracts:publishToMavenLocal \
  :capabilities:role-workflow-contracts:publishToMavenLocal \
  :sdk:proof-contracts:publishToMavenLocal -PskipSigning=true
```

The client declares API dependencies on `yano-x-stdlib-contracts` and
`yano-x-composite-contracts`, which provide the codecs used here, and on the
role-workflow and proof contracts. Its publication
also pins host API/proof dependencies. Resolve that complete published graph;
do not independently mix host and X versions or depend on a sibling checkout.
See [build and test](../../BUILD_AND_TEST.md) and
[distribution builds](../../BUILD_DISTRIBUTIONS.md) for coordinated publication.

The client's dependency is a library. Installing it in your application does
not activate node plugins. Runtime bundles belong in the node's manifested
plugin directory; you do not need `composition/runtime` or devtools compiler
classes on the application's classpath.

## Submit once, then read the receipt

Save the following class as `src/main/java/WorkflowClient.java` alongside your
`build.gradle`. This small complete class exposes two operations. `put` submits the same
registry bytes as the CLI learning fixture; `receipt` reads the result later.
Pass your node's API base URL (ending in `/api/v1`), chain ID, and operation as
arguments. For `receipt`, add the source message ID printed by `put`.

```java
import java.util.Arrays;
import java.util.HexFormat;

import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.proof.OutcomeProofVerifier;
import org.yanoproject.x.stdlib.contracts.KvRegistryContract;

public final class WorkflowClient {
    public static void main(String[] args) {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "Usage: WorkflowClient <api-base-url> <chain-id> <put|receipt> [message-id]");
        }
        var builder = AppChainClient.builder(args[0]).chainId(args[1]);
        String apiKey = System.getenv("YANO_API_KEY");
        if (apiKey != null && !apiKey.isBlank()) {
            builder.apiKey(apiKey);
        }
        AppChainClient client = builder.build();

        switch (args[2]) {
            case "put" -> {
                byte[] body = KvRegistryContract.put(new byte[]{1, 2}, new byte[]{3, 4});
                var submitted = client.submit("records.command.v1", body);
                System.out.println("Submitted source message: " + submitted.messageId());
            }
            case "receipt" -> {
                if (args.length != 4) {
                    throw new IllegalArgumentException("receipt requires a source message ID");
                }
                readReceipt(client, args[3]);
            }
            default -> throw new IllegalArgumentException("Unknown operation: " + args[2]);
        }
    }

    private static void readReceipt(AppChainClient client, String sourceId) {
        byte[] id = HexFormat.of().parseHex(sourceId);
        if (id.length != 32) {
            throw new IllegalArgumentException("Source message ID must contain 32 bytes");
        }
        // A binding receipt is the outcome record of source composite.event-bindings, keyed by the source id.
        var served = client.outcomeProof(BindingReceiptV1.OUTCOME_SOURCE, id, null);
        if (served.isEmpty()) {
            System.out.println("No receipt indexed on this node yet");
            return;
        }
        var proof = served.get().proof();
        var checked = OutcomeProofVerifier.verifyFor(proof,
                OutcomeProofVerifier.Expected.of(BindingReceiptV1.OUTCOME_SOURCE, id),
                proof.stateRoot(), served.get().stateProfile());
        if (!checked.valid()) {
            throw new IllegalStateException("Outcome proof check failed: " + checked.reason());
        }
        OutcomeRecordV1 record = checked.record().orElseThrow();
        BindingReceiptV1 receipt = BindingReceiptV1.decode(record.body());
        if (!Arrays.equals(id, receipt.sourceMessageId())) {
            throw new IllegalStateException("Receipt source ID mismatch");
        }
        System.out.printf("Source block %d; outcome ordinal %d; accepted=%s%n",
                receipt.height(), record.ordinal(), receipt.accepted());
        if (!receipt.accepted()) {
            System.out.printf("Rejected step %s: %s%n", receipt.failedStepOrdinal(), receipt.code());
        }
        for (var step : receipt.steps()) {
            System.out.printf("Step %d: component=%s status=%s binding=%s%n",
                    step.ordinal(), step.targetComponentId(), step.status(), step.bindingId());
        }
    }
}
```

Use `put` once and keep its message ID. After processing, use `receipt` with
that ID. For the two-byte value above, the condition is true and a successful
receipt contains the registry source and derived audit append. The source's
`bindingId` is null because it was submitted externally.

With Java 25 and Gradle 9.1 or later installed, run from the Java application
directory, the one containing `settings.gradle` and `build.gradle`. The project
has no Gradle wrapper; to pin one, run `gradle wrapper --gradle-version 9.4.1`
once and use `./gradlew` instead of `gradle` below. Set `YANO_X_VERSION` as described
above, and replace the API URL and chain
ID with your actual deployment values; the example port is not a promise about
your node configuration. These commands **submit to a running chain**, unlike
the offline tutorials:

```bash
gradle run -PyanoXVersion="$YANO_X_VERSION" \
  --args='http://127.0.0.1:7370/api/v1 records-audit put'
gradle run -PyanoXVersion="$YANO_X_VERSION" \
  --args='http://127.0.0.1:7370/api/v1 records-audit receipt <source-message-id-hex>'
```

> **✓ You should see** `Submitted source message: <64 hex characters>`, then
> `accepted=true` with `Step 0: component=records status=PLANNED binding=null`
> and `Step 1: component=audit status=PLANNED binding=audit-record`.

Set `YANO_API_KEY` through your application's secret-management mechanism when
the node requires it; do not commit it into this source or binding YAML. Use the
node's configured HTTPS endpoint outside a local development environment.

An empty result (404 `NOT_INDEXED`) means this node has no receipt indexed for
that id yet. It is not an authenticated absence: it does not prove rejection or justify
blindly resubmitting. In an application UI,
keep a pending state and query with a bounded retry/backoff policy; report
transport errors separately from a decoded rejected receipt. This sample lets
SDK errors propagate rather than disguising them as “still pending.”

The real methods used are `submit(String, byte[])`, returning
`AppChainClient.SubmitResult`, and `outcomeProof(String, byte[], Long)`,
returning `Optional<AppChainClient.OutcomeProofResult>`. `outcomeProof` reads
the node's outcome route
`GET <api>/app-chain/chains/<chain>/outcomes/composite.event-bindings/<source-message-id-hex>/proof`;
a `null` root height asks for the latest committed root. The result carries the
outcome record, its Merkle path, the block entry and that entry's state proof.
The record's body is the canonical receipt CBOR, not a JSON business object.
The sample checks the proof only against the root the node named; see below for
a trusted root.

## Encode the component command, not arbitrary JSON

The public codec import for registry writes is
`org.yanoproject.x.stdlib.contracts.KvRegistryContract`. Other stock command
codecs include `ApprovalsContract` and `DocTrailContract` in the same package.
For a configured `AppChainClient client`, these are ordinary submission calls:

```java
import org.yanoproject.x.stdlib.contracts.ApprovalsContract;

// Propose now; inspect this submission's receipt before presenting it as pending.
var proposal = client.submit("reviews.command.v1",
        ApprovalsContract.propose("a", new byte[]{1}, 2, 0));

// A later human decision, submitted through the appropriate member's ingress.
var vote = client.submit("reviews.command.v1", ApprovalsContract.approve("a"));
```

These two statements illustrate separate user actions, not an automatic
approval loop. The second distinct member must submit its own later vote.
Ordinary REST submission is signed by the ingress node's member key. Two HTTP
users or two SDK objects pointing at the same member do not become two distinct
voters. Actor-signed governed approvals carry their own business authorization
inside the command; see the [governed examples](03-approval-workflows.md#governed-dpp-and-feed-examples).

`ApprovalsContract.propose` takes an item ID, payload bytes, required vote count,
and `deadlineMillis`; zero means no deadline in this example. Component topics
come from the deployed YAML. Do not substitute
`ApprovalsContract.DEFAULT_TOPIC` (`approvals.command.v1`) for
`reviews.command.v1` unless your configured ingress actually uses it.

For direct document-trail use, the encoder is
`DocTrailContract.append(String entityId, byte[] entryHash, String reference)`.
In this workflow, however, the binding performs that append after approval.
Submitting another append from the client would be a separate command, not
completion of the existing atomic cascade.

`submitText` and `submitTyped` also exist in the generic SDK, but they do not
change the receiving component's wire contract. JSON representing an order is
not automatically a registry put. Wrap application bytes with the correct
command codec; use the declared application schema for governed map actions.

## Treat acceptance, execution, and proof as separate results

`submit` succeeds on HTTP 202. That confirms submission into the host processing
path, not the success of any derived action. A finalized receipt's `accepted()`
is the cascade outcome. A step's status names what it planned (`PLANNED` or
`EFFECT_PLANNED`) in accepted and rejected receipts alike; it committed only when
the receipt is accepted. A `PLANNED` step inside a rejected receipt did not
commit. In the approval workflow, an accepted proposal receipt means the
proposal succeeded, not that approval has already happened.

An authenticated proof is a further step. The record bytes alone do not prove
finality to a caller that does not trust the serving node. Pass a state root you
already trust to `OutcomeProofVerifier.verifyFor` instead of the proof's own
root: it checks the record's Merkle path to the block entry's outcome root and
the entry's state proof under that root. The trusted root must come from
independently verified chain identity and finality or anchor information, not
from the same response. `client.outcomeProof(source, id, height)` proves under
the root at an exact retained height.

Use the [registry and proofs tutorial](../tutorials/02-registry-and-proofs.md)
and [anchor verification tutorial](../tutorials/07-anchors-and-verification.md)
for that trust boundary. Derived commands are not independently signed
finalized messages, so a source-message inclusion proof and a binding receipt
outcome proof answer different questions.

If the host rejects admission with `COMMAND_PAYLOAD_TOO_LARGE` or
`COMMAND_WORK_EXCEEDED`, fix the command/profile problem before retrying. If a
finalized receipt rejects dynamically, retain it, correct the cause, and submit
a fresh message only when appropriate. A message id finalizes once, so its
receipt is terminal. A fresh ID does not bypass authorization, business idempotency,
or one-use approval consumption. See the
[submission/retry reference](../DECLARATIVE_BINDINGS.md#submission-validity-and-retry).

## Source anchors for the API

The dependency coordinates are defined in `config/artifacts-v1.json`; transitive
contract dependencies are declared in `sdk/client/build.gradle`. The methods
above come from `AppChainClient`, `KvRegistryContract`, `ApprovalsContract`,
`DocTrailContract`, and `BindingReceiptV1`. The receipt is emitted as an outcome
record by `EventBindingWorkflow`; the outcome route is served by the node.

Existing verification sources include `AppChainClientSubmitTest`,
`AppChainClientQueryTest`, and `DeclarativeBindingsRuntimeTest`, which exercises
approval/audit receipts and persisted restart through the host. The snippets
here are source-checked examples; this page does not claim a new build or test
run. The broader [app ledger user guide](../../APP_CHAIN_USER_GUIDE.md) covers
the remaining SDK and transport features.

[Next: Operate and evolve a pinned workflow](05-operations-and-upgrades.md)
