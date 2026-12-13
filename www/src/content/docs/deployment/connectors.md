---
title: "Optional first-party connectors"
description: "Kafka, S3-compatible storage, IPFS/Kubo, Cardano payments and the local file publication store are maintained Yano X integrations. Their bundles ship as…"
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/OPTIONAL_CONNECTORS.md"
---
Kafka, S3-compatible storage, IPFS/Kubo, Cardano payments and the local
`file` publication store are maintained Yano X integrations. Their bundles
ship as default bundles in the `plugins/` directory of the Yano X JVM
distribution (`config/jvm-distribution-v1.json`):

| Integration | Plugin bundle id |
|---|---|
| Kafka | `org.yanoproject.x.kafka` |
| S3-compatible object storage | `org.yanoproject.x.objectstore.s3` |
| IPFS/Kubo | `org.yanoproject.x.ipfs` |
| Cardano payments | `org.yanoproject.x.effects.cardano` |
| Local `file` publication store | `org.yanoproject.x.publication.file` |

Their capabilities are still `FIRST_PARTY_OPTIONAL`: a bundle in `plugins/`
does nothing until a chain selects its capability and configures it, and
selecting one does not provision an external service. Yano's own
distribution, and its native image, include none of them.

## Packaging matrix

| Integration | Capabilities | JVM bundle task | External ownership |
|---|---|---|---|
| Kafka | `executor:kafka`, `sink:kafka` | `:connectors:kafka:shadowJar` | Brokers, TLS/SASL identity, credentials, topic ACLs and retention |
| S3-compatible object storage | `executor:objectstore-s3` | `:connectors:objectstore-s3:shadowJar` | Versioned buckets, create-only policy, credentials, encryption and retention |
| IPFS/Kubo | `executor:ipfs` | `:connectors:ipfs:shadowJar` | Kubo API identity, authentication, pin durability and replication |
| Cardano payments | `executor:cardano-payment` | `:connectors:effects-cardano:shadowJar` | Funded payer, signing-key custody, backend trust, caps and reconciliation |

An extracted Yano X JVM distribution needs no extra step. To replace a
bundle with one built from source, build it from the repository root, for
example:

```bash
./gradlew :connectors:kafka:shadowJar
```

Copy only the resulting `*-bundle.jar` into the `plugins/` directory of the
extracted Yano X distribution, in place of the shipped one. Keep the plugin
version aligned with the Yano release:

```bash
cp connectors/kafka/build/libs/*-bundle.jar ~/yano-x/yano-x-jvm-*/plugins/
```

`appchain seal` records the SHA-256 of every JAR in `plugins/`, and
`appchain join` and `appchain start` refuse a distribution whose `plugins/`
has a JAR added, removed, or replaced. For a new application, every operator,
the coordinator included, installs the same connector JAR before `seal`. To
add one to a running application, the operators agree on it, and each copies
the identical JAR, runs `appchain stop`, then
`appchain join <app>.chain --accept-bundles`, then `appchain start`.

The setup commands read only `<extracted Yano X>/plugins/`. On a node set up
with `appchain join`, do not point `yano.plugins.directory` anywhere else: the
node would load bundles the sealed set does not cover.

Do not copy a thin build-time JAR into the JVM plugin directory. These connector
bundles are JVM-only and cannot be installed beside Yano's native executable.

## Configuration boundary

Consensus records contain a stable effect type, target alias, and bounded
action payload. Endpoints, credentials, wallet keys, TLS material, bucket
names, and broker/Kubo/backend policy are node-local. Never put them into an
effect payload, setup draft, sealed `.chain` file, or shared consensus YAML.

On a node set up with `appchain join`, put a connector's node-local settings
in `config/local.yaml` in the node directory. `join` creates that file and
never rewrites it, and its values win over the generated `config/node.yaml`.
`start` refuses it if it sets any sealed consensus setting. Supply credentials
through the environment or a secret provider, not in the file itself.

At-least-once execution is intentional. Targets must use the effect ID as an
idempotency key or provide the connector's documented reconciliation
semantics. An accepted effect is not proof that the external system acted;
verify the incorporated result and the external receipt.

## Kafka

Kafka contributes two independent features:

- `sink:kafka` publishes finalized app blocks; and
- `executor:kafka` executes allowlisted `kafka.publish` effects.

The sink and executor have separate configuration. Both require a node-local
security profile and operator-owned topic policy. See the
[Kafka integration guide](https://github.com/bloxbean/yano-x/blob/main/connectors/kafka/README.md).

## S3-compatible object storage

The `object.put` executor promotes a pre-staged, hash-verified object into a
versioned immutable destination. The target configuration owns endpoints,
buckets, credentials, encryption and retention. Its create-only bucket-policy
and version-history requirements are part of correctness, not optional
hardening. See the
[object-store guide](https://github.com/bloxbean/yano-x/blob/main/connectors/objectstore-s3/README.md).

## IPFS/Kubo

The `ipfs.pin` executor pins an already known CID. It does not add document
bytes, derive a CID, expose a gateway, or promise permanent replication. See
the [IPFS guide](https://github.com/bloxbean/yano-x/blob/main/connectors/ipfs/README.md).

## State-publication stores

A payments ledger in `published` data-availability mode (ADR-059 D8g §7) publishes each anchor advance's state
change before the members co-sign it. The stores are plugins of contribution kind `state-publication-store`, one type
per bundle:

| Type | Bundle | Use |
|---|---|---|
| `s3` | `org.yanoproject.x.objectstore.s3` (`:connectors:objectstore-s3:shadowJar`) | S3-compatible buckets: AWS S3, MinIO, RustFS |
| `ipfs` | `org.yanoproject.x.ipfs` (`:connectors:ipfs:shadowJar`) | Kubo add and pin, gateway reads. Optional. |
| `file` | `org.yanoproject.x.publication.file` (`:connectors:publication-file:shadowJar`) | A local directory, for demos and tests only. It never counts as independent, and on a mainnet domain never counts toward `min-retrievable`. |

The three bundles ship in the `plugins/` directory of the Yano X JVM distribution
(`config/jvm-distribution-v1.json`). A store type is selected by the node-local settings
`yano.app-chain.state-publication-stores.<type>.targets.<alias>.*` and named in `anchor.publication.stores`; a type
whose plugin is missing refuses startup. This is separate from the `object.put` and `ipfs.pin` effect executors of
the same bundles: a store needs no effect configuration. Store credentials are read from files named in the settings.
See [State publication and data availability](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/STATE_PUBLICATION.md#stores) for every setting.

## Cardano payments

The `cardano.payment` executor controls material funds and therefore has a
stricter readiness boundary. Use an operator-controlled payer, explicit
network/backend, transaction cap, protected signing credential, and a funded
testnet rehearsal before production. See the
[Cardano effects guide](https://github.com/bloxbean/yano-x/blob/main/connectors/effects-cardano/README.md).

## Release and demo distinction

The evidence demo stages Kafka, S3 and IPFS plugins and local services to prove
the complete scenario. The Compose environment is not how they are packaged.
Always use the release capability catalog
(`./yano.sh appchain capabilities`) and the bundles in the distribution's
`plugins/` directory, not the contents of a demo Compose environment, as
packaging truth.
