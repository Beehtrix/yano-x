---
title: "Build from source"
description: "For a first run, use a release download. Build from source when you want the current checkout or need to change Yano X. For released host versions, the…"
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/site/build-from-source.md"
---
For a first run, use a [release download](/start-here/release-downloads/).
Build from source when you want the current checkout or need to change Yano X.
For released host versions, the build resolves the matching Yano distribution
automatically. Unpublished host versions require exact local or staged inputs.

:::note[Two different build tracks]
This page is the **user** track: build the distribution, run it, move on. If
you are changing Yano X itself — or changing Yano and Yano X together — read
[Developing Yano X](/contributing/) instead. Mixing the two is the most common
source of confusion, because the contributor track needs Maven Local and
several `-P` flags that released builds do not.
:::

## Prerequisites

| Requirement | Notes |
|---|---|
| **Java 25** | Required. Check with `java -version`. |
| Git | To clone the repository. |
| ~2 GB disk | The base Yano JVM ZIP alone is around 280 MB, plus Gradle caches. |
| `bash`, `curl`, `jq`, `python3`, `openssl` | Used by the showcase and the tutorials. |
| Docker Desktop | Only for the full evidence/connector demo. |

Gradle itself does not need to be installed — the repository ships a wrapper.

## Build

```bash
git clone https://github.com/bloxbean/yano-x.git
cd yano-x
./gradlew clean build -PskipSigning=true
```

For a checkout pinned to a released or published-snapshot host version, no `-PyanoVersion`,
`-PuseMavenLocal`, or `-PyanoJvmDist` override is needed. If the version table
below says **Local build required**, first publish that exact Yano version and
build its ordinary JVM ZIP, following [Developing Yano X](/contributing/).
Then supply the matching inputs explicitly:

```bash
./gradlew clean build -PskipSigning=true \
  -PyanoVersion=<exact-locally-published-yano-version> \
  -PyanoJvmDist=/absolute/path/to/yano-<same-version>.zip \
  -PuseMavenLocal=true
```

### Host version and distribution inputs

`gradle.properties` pins the exact Yano host line Yano X is built against. For
the latest release it is:

<!-- catalog:versions-start -->

| Value | Current |
|---|---|
| Yano X version | `0.1.0-pre6` |
| Yano host version | `0.1.0-pre23-a865ade-SNAPSHOT` |
| Maven group | `org.yanoproject.x` |
| Java | `25` |
| Base Yano JVM ZIP | [`yano-0.1.0-pre23-a865ade.zip`](https://repo.bloxbean.org/dist/snapshots/yano/0.1.0-pre23-a865ade/yano-0.1.0-pre23-a865ade.zip) |

<!-- catalog:versions-end -->

Between releases, `main` carries the next `-SNAPSHOT` version and may pin a
newer host; a checkout's own `gradle.properties` is authoritative for its
build.

When `yanoVersion` identifies a published release, the distribution tasks
resolve and cache the matching ordinary Yano JVM ZIP from
the corresponding `bloxbean/yano` GitHub release automatically. The URL
convention is:

```text
https://github.com/bloxbean/yano/releases/download/v<version>/yano-<version>.zip
```

For a published release, `-PyanoJvmDist` optionally overrides that asset.
For a published BloxBean commit snapshot (`<base>-<commit>-SNAPSHOT`) the ZIP
and its manifest are resolved from `https://repo.bloxbean.org/dist/snapshots/yano/`
and the ZIP is checked against the manifest. `-PyanoJvmDist` is required only
for locally staged or locally built Yano versions, whose Maven artifacts and ZIP
must carry the same exact build identity; it skips the manifest check.

`-PskipSigning=true` skips artifact signing, which is only relevant when
publishing.

## What you get

One reproducible archive, `distribution/jvm/build/distributions/yano-x-jvm-<version>.zip`:
the standard Yano JVM distribution, the default and optional Yano X plugin
layout, the command-line and deployment tools, App-Chain Studio, the local
showcase, and identity manifests for both projects. **This is what you run.**

It includes the repository `LICENSE` and a normalized CycloneDX 1.6 SBOM under
`sbom/`, and preserves the host's license as `LICENSE.yano` and its SBOM as
`sbom/yano.cdx.json`.

Inside the JVM archive, everything sits under a single `yano-x-jvm-<version>/`
directory (a `-SNAPSHOT` suffix is stripped from that directory name, so a
`0.1.0-SNAPSHOT` build unpacks to `yano-x-jvm-0.1.0/`):

```text
yano-x-jvm-<version>/
├── yano.sh                       # the public CLI and node launcher
├── yano.jar
├── config/                       # chain definitions and network genesis
│   └── schema/                   # component catalog, snapshot, and metadata-trust schemas
├── plugins/                      # the default, conflict-free bundle selection
├── tools/
│   ├── lib/                      # jars shared by the Yano X command-line tools
│   ├── yano-plugins/             # plugin catalog validator (from the Yano host)
│   ├── yano-appchain/            # the setup CLI and tools behind `yano.sh appchain`
│   ├── composite-profile/        # profile-governance.py, the composite-profile governance CLI
│   └── yano-deploy/ …            # deployment CLI and product CLIs
├── studio/                       # App-Chain Studio (binding and topics editors)
├── skills/configure-yano-appchain/   # the first-party AI agent skill
├── examples/
│   ├── showcase/                 # the local multi-node showcase
│   └── evidence/                 # the evidence demo harness and runner
├── docs/                         # the repository documentation set
├── sbom/
└── LICENSE, LICENSE.yano
```

Two of those are easy to miss: `studio/` is the same App-Chain Studio, with
its binding and topics editors, [hosted on this site](/studio/), and
`skills/configure-yano-appchain/` is a version-matched agent skill — see
[Using Yano X with AI agents](/ai/).

## Unpack and check

```bash
unzip distribution/jvm/build/distributions/yano-x-jvm-*.zip -d ~/yano-x
cd ~/yano-x/yano-x-jvm-*

./yano.sh appchain help
./yano.sh appchain recipes
./yano.sh appchain capabilities
```

`recipes` and `capabilities` print what this exact build can do. They are the
authoritative answer for your version — the [recipe catalog](/recipes/) and
[capability catalog](/reference/capabilities/) on this site are generated from
the same source files, but the binary in your hands always wins.

To see the build run, rehearse an application on this machine. `try` sets up
three operators' nodes on a private devnet under `./appchain-try/`, starts them,
and finalizes one message on every node:

```bash
./yano.sh appchain try
./yano.sh appchain status --node-dir appchain-try/alice/yano-node
./yano.sh appchain try --clean    # stop the nodes and delete the rehearsal
```

The [first tutorial](/tutorials/01-first-app-chain/) starts the same way, and
the [local showcase quickstart](/start-here/quickstart/) runs from
`examples/showcase/` inside the same archive.

## The default plugin selection

`plugins/` is an activatable selection, not an indiscriminate copy. All runtime
bundles are published and versioned independently; the default distribution
activates every one that can coexist.

## Building against a different Yano version

If you need a Yano line other than the pinned one — a newer pre-release, a
commit snapshot, or a staged build — pass it explicitly:

```bash
# A different released Yano version: the ZIP still resolves from its release.
./gradlew clean build -PyanoVersion=<released-yano-version> -PskipSigning=true

# A Yano commit snapshot, e.g. 0.1.0-pre18-3c73341-SNAPSHOT: the jars resolve
# from repo.bloxbean.org/maven/snapshots and the ZIP from the matching
# repo.bloxbean.org/dist/snapshots/yano/<version>/ (version without -SNAPSHOT).
./gradlew clean build -PyanoVersion=<yano-snapshot-version> -PskipSigning=true

# A staged Maven repository plus an exact ZIP.
./gradlew clean build \
  -PyanoVersion=<staged-yano-version> \
  -PyanoRepository=/absolute/path/to/yano-staging \
  -PyanoJvmDist=/absolute/path/to/yano-<build-identity>.zip \
  -PskipSigning=true
```

The Maven version and the JVM ZIP identity must match exactly. `verifyYanoInputs`
rejects a base ZIP whose root directory, JAR implementation version, or
distribution manifest disagrees with `yanoVersion`, and a snapshot ZIP whose
SHA-256 differs from its published `manifest.json`. Snapshots never fall back to
a GitHub release asset, and locally built or staged versions must supply
`yanoJvmDist`.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `Unsupported class file major version` or a Java-version error | Yano X requires Java 25. Point `JAVA_HOME` at a 25 JDK. |
| The build tries to reach Maven Local and fails | `mavenLocal()` is disabled unless `-PuseMavenLocal=true`. That flag belongs to the contributor track; you should not need it. |
| A missing release asset for `yanoVersion` | You are on a staged or locally built Yano version. Supply `-PyanoJvmDist` with the exact matching ZIP. |
| `Could not find org.yanoproject-snapshot:yano` | Yano publishes snapshot jars and the snapshot ZIP in separate workflows; the ZIP for that commit is not published yet. Wait for it, or pick a commit listed in `repo.bloxbean.org/dist/snapshots/yano/latest.json`. |
| `verifyJvmOnlyBuild` fails | Something introduced a native-image build or distribution task. Yano X is JVM-only by decision. |
| A native Yano distribution cannot load Yano X plugins | Use the `yano-x-jvm` archive. |

For the full matrix of build tasks and verification gates, see
[Build and test](https://github.com/bloxbean/yano-x/blob/main/docs/BUILD_AND_TEST.md)
and
[Build distributions](https://github.com/bloxbean/yano-x/blob/main/docs/BUILD_DISTRIBUTIONS.md).
