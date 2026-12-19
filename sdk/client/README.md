# Yano App-Chain Client

Java client SDK for applications that talk to a Yano app chain over REST and
SSE.

This module is deliberately light. It does not depend on the Yano runtime or
Yaci networking stack. It provides:

- REST submit/read/status/block/proof operations, including bounded committed-state queries
- SSE subscription with reconnect and duplicate suppression
- typed submit/subscribe helpers using caller-provided encoders/decoders
- AES-GCM group-body encryption helper
- profile-aware MPF/classic-JMT and composed effect-proof verification
- typed stock-machine commands and verified state decoding through
  `StdlibAppChainClient`
- advisory authenticated-map encoding/schema/plugin preflight through
  `AuthenticatedMapPreflight`
- governed authenticated-map action/proposal construction with external signing
- bounded same-root authenticated-map composite proof-bundle verification
- topic frames, offline owner signing and delegation issuance through the core wire codec

See also:

- [App-chain user guide](../../docs/APP_CHAIN_USER_GUIDE.md)
- [App-chain tutorial](../../docs/APP_CHAIN_TUTORIAL.md)
- [Yano core host boundary](../../docs/core-host.md)
- [ADR-006](../../adr/app-layer/006-appchain-enterprise-extensions-and-zk.md)

## Usage

```java
import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.client.EffectProofVerifier;
import org.yanoproject.x.client.Hex;
import org.yanoproject.x.client.ProofVerifier;

AppChainClient client = AppChainClient.builder("http://localhost:7070/api/v1")
        .chainId("orders-chain")       // optional for single-chain nodes
        .apiKey("secret")              // optional, when REST auth is enabled
        .build();

var submitted = client.submitText("orders", "order-1");
var tip = client.tip();

// A message is proven by its path and its block's entry (ADR-071), not by a state key.
MessageProofVerifier.TrustContext trusted = loadFromIndependentlyVerifiedAnchor("orders-chain");
var proofPackage = client.messageProofPackage(Hex.decode(submitted.messageId()), trusted.height());
boolean verified = proofPackage.isPresent()
        && MessageProofVerifier.verify(proofPackage.orElseThrow(), trusted).accepted();

// A state key's value is proven by an MPF proof of that key.
var proof = client.proof("account/alice".getBytes(StandardCharsets.UTF_8));
ProofVerifier.TrustedStateRoot trustedRoot = loadFromIndependentlyVerifiedAnchorRoot(
        "orders-chain", proof.orElseThrow().committedHeight());
boolean present = proof.isPresent() && ProofVerifier.verify(proof.orElseThrow(), trustedRoot);
```

State-proof responses are transport-bounded and bind the key, optional value,
proof wire, root, and `committedHeight` to one atomic committed snapshot.
State keys are limited to 256 bytes; values and proof wires are each limited
to 1 MiB before JSON hex expansion.
`finalizedAtHeight`, when present, is the legacy height at which a message-id
key was included; it is not the proof snapshot height. A missing `valueHex`
with a proof is an exclusion proof and can be checked with
`ProofVerifier.verifyExclusion(...)`.

The trusted object binds chain id, exact profile, genesis id, height, root, and
its acquisition source. Obtain those fields from a locally verified block
chain, a threshold certificate under independently pinned membership, or a
Cardano anchor transaction/datum verified independently of the proof-serving
node:

```java
var trusted = new ProofVerifier.TrustedStateRoot(
        "orders-chain", verifiedAnchor.profile(), verifiedAnchor.genesisIdHex(),
        verifiedAnchor.height(), verifiedAnchor.stateRootHex(),
        ProofVerifier.TrustedRootSource.CARDANO_ANCHOR);
boolean verified = ProofVerifier.verify(proof.orElseThrow(), trusted);
```

When an envelope carries its finalized block header and certificate,
`ProofVerifier.verifyCertified(...)` can authenticate the root directly under
a caller-pinned membership set, threshold, and consensus-context digest for the
target height. Obtain these trust inputs independently of the proof envelope.
The verifier uses the release-matched version-3 header and domain-separated
commit digest from Yano core, verifies distinct Ed25519 signers, binds the exact
commitment identity, and then dispatches the native proof by profile. All header
commitments, including view, proposer, and justification digest, are authenticated.

Effect emissions have a composed proof from canonical record bytes through
the block's ordered effects root into that block's historical state root:

```java
var lookup = client.effectProof(42, 0);
boolean verified = lookup.available() && EffectProofVerifier.verifyFor(
        lookup.proof(), independentlyTrustedStateRootAtHeight42,
        "orders-chain", 42, 0);
```

The lookup distinguishes `NOT_FOUND` from `PRUNED`; archive a proof before the
node's effect-record retention horizon when long-lived evidence is required.
An L1 anchor root can be compared directly only when it anchors height 42;
for a later anchor, authenticate block 42's certificate/hash-chain link to the
anchored descendant separately.

## Committed-state queries

Generic state-machine queries keep their request and result codec-neutral while
preserving the exact committed snapshot metadata returned by the node:

```java
record PassportRequest(String assetId) {}
record PassportView(String assetId, String status) {}

CborCodec<PassportRequest> requests = CborCodec.of(PassportRequest.class);
CborCodec<PassportView> views = CborCodec.of(PassportView.class);

var result = client.query("passport/read",
        requests.encode(new PassportRequest("asset-1")));
PassportView view = views.decode(result.payload());

System.out.println(result.committedHeight() + " " + Hex.encode(result.stateRoot()));
```

The path must use the canonical ADR-011.3 relative-path grammar. Parameters are
limited to 64 KiB and results to 1 MiB. `stateRoot()` and `payload()` return
defensive copies. The root identifies the snapshot used by the query; the
opaque payload is not itself a Merkle proof. Committed-state queries are always
chain-scoped, so the client builder must set `chainId`.

Submit, committed-query, and state-proof responses use strict bounded readers;
provider response bodies and API keys are never reflected in their errors.

## SSE

```java
AutoCloseable subscription = client.subscribe(-1, "orders", message -> {
    System.out.println(message.height() + ":" + message.index()
            + " " + message.messageId());
});

// later
subscription.close();
```

`fromHeight = -1` starts live-only. Any non-negative height replays from that
height and then follows new finalized blocks.

## Typed Payloads

Typed submission methods accept encoder functions, so application payloads do
not need to implement a framework codec interface.

```java
record Order(String id, long amount) {}

CborCodec<Order> codec = CborCodec.of(Order.class);

client.submitTyped("orders", new Order("o-1", 100), codec::encode);
client.subscribeTyped(1, "orders", codec::decode, (order, envelope) -> {
    System.out.println(order.id());
});
```

## Stock state-machine contracts

`StdlibAppChainClient` uses the no-SPI `yano-x-stdlib-contracts` artifact. It
submits canonical bounded commands and can resolve an independently trusted
root for every returned proof before decoding state:

```java
StdlibAppChainClient stock = new StdlibAppChainClient(client, proof ->
        trustedRootArchive.require(proof.chainId(), proof.profile(),
                proof.genesisIdHex(), proof.committedHeight()));

stock.kvPut("supplier-42".getBytes(UTF_8), "active".getBytes(UTF_8));
stock.propose("release-17", payload, 2, 0);
stock.mint("customer-42", BigInteger.valueOf(100));
stock.appendDocument("case-9", documentHash, "ipfs://bafy...");

var balance = stock.balance("customer-42");
```

The convenience topics are versioned (`*.command.v1`), but topics are routing
labels rather than state-machine identities. A successful submit proves
acceptance only; read the verified state after finalization for the outcome.

Authenticated-map applications can decode the chain's canonical genesis and
fail locally before HTTP submission:

```java
var preflight = AuthenticatedMapPreflight.fromEncodedGenesis(genesisBytes);
var mutation = AuthenticatedMapContract.Mutation.put("products", key, value);
stock.authenticatedMapMutate(mutation, preflight);
```

This is advisory. `REJECTED` and plugin `UNAVAILABLE` results stop the client
call, while authoritative validation still occurs during state application.
See the [authenticated-map validation guide](../../docs/appchain/state-machines/authenticated-map-validation.md).

For `governed-role` and `approval` collections, construct the complete action
with `AuthenticatedMapAuthoring`. `directSigningRequest(...)` returns the exact
Ed25519 preimage for a caller-owned wallet or HSM; `completeDirectSignature(...)`
verifies the returned signature before it can be submitted. The client also
submits actor-signed approval statements and actor/policy governance commands,
but it does not store or infer actor private keys.

`AuthenticatedMapProofBundle` verifies the native proofs and semantic links
among an entry, receipt, consumption record, frozen policy, actor/organization
revisions, proposal decisions, or administrator-governance records. Facts must
share the exact chain/profile/genesis/height/root, use the frozen composite
physical keys, and bind to an independently trusted root or pinned finality
certificate. JSON domain projections are not a substitute for these canonical
record and proof checks.

See the full [authenticated-map state-machine guide](../../docs/appchain/state-machines/authenticated-map.md)
for governed genesis, offline CLI authoring, domain routes, and proof assembly.

The optional Cardano History companion client fetches exact-height typed protocol-parameter, stake,
proposal-lifecycle, and DRep-distribution proofs and binds those proofs to
an independently selected `AnchorDatumV1` and evaluates their application semantics. MPF bundles
can also be consumed by the reference Cardano validator; classic-JMT bundles provide the same
semantic checks off-chain only.

## Test

```bash
./gradlew :sdk:client:test
```

## Notes

- REST base URL must include the Yano API prefix, for example
  `http://localhost:7070/api/v1`.
- Use `chainId(...)` when a node hosts multiple app chains.
- `ProofVerifier.verifyInternalConsistency(proof)` checks only the proof against the root carried by that
  same envelope. It makes no chain-authenticity claim.
- The release-matched verifier accepts the exact `mpf-blake2b256-v1` and
  `jmt-blake2b256-v1` metadata/codec contracts. The declared Poseidon profile
  remains fail-closed until its Phase 4 dependency is released and pinned.
- CCL `0.8.0-pre5` is the current development baseline, not a production
  dependency approval.


## Topic writers and delegated sessions

`TopicAuthoring` uses the exact Yano core `TopicWireCodec` and `StrictEd25519`
implementation selected by this build. Its `Signer` exposes only a public key
and a signing operation. Implement it with a protected key file, an HSM or an
external signer; the SDK never sends private keys to a node.

```java
// issuer implements TopicAuthoring.Signer. Load its private material from a file or HSM.
var delegation = TopicAuthoring.issueDelegation(chainId, generationId,
        sessionPublicKey, "games/neon-rush/", notBefore, notAfter, issuer);

// sessionSigner implements Signer for the delegation's session key.
var request = TopicAuthoring.prepareWrite(chainId, generationId,
        "games/neon-rush/rides", ridePayload, TopicAuthoring.nonce(), notAfter, delegation);
var result = new TopicClient(client).signAndSubmit(request, List.of(sessionSigner));
```

Obtain `generationId` from the chain's topic registry, then pin it for the
session. Delegations bind the chain, generation, delegate, scope and validity
window. Writes bind those fields plus the exact payload hash, nonce and expiry.
A fresh write gets a fresh nonce. A retry sends the same signed frame; a replay
refusal must not be treated as a newly accepted write.

For offline k-of-n writes, save `WriteRequest.signingBytes()`, gather signatures
and call `completeWrite`. For registry commands use `signRegistry`,
`addRegistrySignature` and `completeRegistry`. These helpers verify all supplied
signatures and canonicalize signer order. They do not decide whether signers
meet the current policy threshold: the committed registry does that.

`verifySignatures` checks signature consistency only. Complete authorship
verification also needs the original message proof, chain generation, effective
policy proof at the message's candidate height, and independently trusted roots.
The CLI's `appchain topics verify` performs that bundle verification.

Catch `AppChainClientException` and inspect `status()` / `code()` to distinguish
refusals such as `TOPIC_PROOF_REPLAYED`, `TOPIC_PROOF_EXPIRED` and
`TOPIC_COMMAND_STALE`; response details and API credentials are omitted from
exceptions. The browser client lives in [sdk/javascript](../javascript/README.md).
