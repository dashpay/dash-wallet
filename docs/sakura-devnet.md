# Sakura Devnet

The `devnet` flavor targets `devnet-sakura`. Its application ID is
`org.dash.wallet.devnet`, reusing the existing Firebase-registered devnet app.
Only one devnet is supported at a time; this ID shares app storage with any
previously installed wallet using the same ID, but is separate from testnet and mainnet.
Wallet, chain, and bootstrap filenames use the existing `-sakura` suffix mechanism.
No DashJ release or key-derivation changes are required.

## Prerequisites

- No manual SDK install. The root `build.gradle` pins the legacy Platform SDK
  (`dppVersion`) and the Kotlin SDK (`dashSdkVersion`). Gradle resolves both
  from the configured repositories.
- Set `sakuraSporkAddress` in local.properties or with `-PsakuraSporkAddress=...`.
  This is the operator's public signing address, never a private key. No other
  devnet's address is substituted. Missing values fail the devnet build; malformed
  addresses are also rejected when constructing the network parameters.
- Core port defaults to `20001` by assumption; override with `-PsakuraCorePort=...`.
- Set `devnetQuorumUrl` in `local.properties` or with
  `-PdevnetQuorumUrl=https://<your-quorum-service>`. The wallet accepts HTTPS
  base URLs with an optional path prefix and strips trailing slashes. The SDK
  discovers active DAPI nodes from `/masternodes` at startup. A missing,
  malformed or unavailable service fails startup. Android cleartext traffic
  is disabled for this flavor, including redirects from discovery.
- Supply numeric Core seed addresses in the selected `DevNetParams` masternode
  lists or DNS seeds. The wallet uses their configured Core port, discards
  hostnames and refuses an empty numeric peer list. SPV starts and restarts
  independently of the DAPI feed. Its headers are stored separately for each
  devnet genesis hash. Reset the wallet before reusing an installation for a
  different devnet because the SDK wallet database is shared by this flavor.
- Devnet proof verification uses only the selected SPV chain's quorum keys.
  Keep SDK L1 sync enabled. Until it syncs, or if DAPI serves another chain,
  unverified identity and balance results are unavailable. A failed lookup
  stops resumed registration before another identity write. The SDK may still
  prefetch remote quorum lists during construction but cannot use their keys
  as a fallback for proof verification. After SDK cutover, legacy Platform
  proof reads on devnet are unavailable because the SDK exposes only unproved
  DAPI keys to the legacy bridge. Identity recovery, including asset-lock
  lookup, DPNS names, voting status and profile reads, uses the SDK directly.
  The SDK returns no domain creation dates. Recovery retains a confirmed
  primary name when possible, prefers contestable names and otherwise uses
  index order. Recovery defers on a full 100-row page of usernames, contested
  names or active contenders to avoid paying for a name twice. The SDK returns
  finalized contests in full, so recovery accepts those even at 100 or more rows.
- For paper-wallet sweeps the selected devnet's Insight service must support
  HTTPS for both UTXO lookup and transaction broadcast.
- If Core uses custom `-llmqdevnetparams` for `LLMQ_DEVNET`, supply both
  `devnetLlmqSize` and `devnetLlmqThreshold` as Gradle properties or in
  `local.properties`. The threshold must be between 1 and the size, up to 65535.
  Both default to zero, which tells the SDK to use its own devnet defaults.

Build with `./gradlew :wallet:assembleDevnetDebug`.
The local, Git-ignored `wallet/google-services.json` must contain
`org.dash.wallet.devnet` so Firebase-dependent startup workers can initialize.

## Validation Still Required

Core peers come from the Sakura status page's 13 validator IP addresses.
The SDK supplies HTTPS DAPI endpoints on port 1443. Core protocol is 70240.
Sakura explicitly selects `LLMQ_DEVNET_DIP0024` (105) for rotated InstantSend
quorums and `LLMQ_DEVNET_PLATFORM` (107) for Platform. The generic DashJ devnet
defaults (`LLMQ_60_75` / `LLMQ_100_67`) do not match Sakura. In particular, choosing
the wrong rotated type makes DashJ reject valid offset quorum base blocks as
"Quorum block height does not match interval", preventing fresh Platform quorums
from reaching the proof-verification context provider. Standard DKG intervals,
signature validation, and proof validation are unchanged. Other activation and
quorum-role defaults still require operator confirmation.

Observed sources: the [public Sakura network status API](https://status.testnet.networks.dash.org/api/networks/devnet-sakura)
reports `llmq_devnet_dip0024` and `llmq_devnet_platform`; the rejected
[base block](https://insight.sakura.networks.dash.org/insight-api/block/725b5a33ece6f5087d0aac70ee526c4c5e680218a90fcbb615d74b5114604248)
is at height 164497 (48-block cycle, rotation index 1). The Samsung proof callback
requested Platform quorum type 107. No public quorum-server keys are injected
into the trusted local quorum cache.

Before funding the wallet, confirm Core synchronization, refresh the Platform
protocol version, check fresh block timestamps, and fetch a data contract with
proof verification enabled. Confirm that a different devnet’s DAPI endpoint cannot supply a verified
identity or balance and that SPV can restart during a feed outage.

Source: https://status.testnet.networks.dash.org/n/devnet-sakura/connect
