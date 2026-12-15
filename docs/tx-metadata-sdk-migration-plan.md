# txMetadata migration plan for `feat/kotlin-sdk-phase-2`

**Updated:** 2026-12-15

**Target:** Replace `org.dashj.platform` txMetadata reads and writes with the pinned Kotlin SDK, preserve existing encrypted documents, and restore every document for an identity. This is the txMetadata work needed for [dash-wallet #1540](https://github.com/dashpay/dash-wallet/issues/1540) and [#1541](https://github.com/dashpay/dash-wallet/issues/1541).

**Status:** The migration branch includes wallet PR #1834 at `61f0a6f2724c`. Production restore uses int05 generic search and passes the last document ID to `startAfter` on each full page. It then calls the existing wallet decryptor and Room importer. The controlled Android fixture recovered every memo from 101 documents sharing one timestamp. [Wallet PR #1834](https://github.com/dashpay/dash-wallet/pull/1834)

## Current state and decisions

- Restore fetches all matching `wallet-utils.txMetadata` documents before importing any of them. A failed page propagates to the caller, so that attempt cannot advance the stored timestamp. A later incremental sweep keeps the existing inclusive lower bound and recent-update overlap. Fresh restores start at zero.
- Legacy `BlockchainIdentity.decryptTxMetadata` still derives the keys and decodes the payloads. Publishing still uses the legacy SDK. The separate `SdkTxMetadataSource` supplies local transaction rows for the importer. [Restore reader](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueries.kt)
- Contact requests use a dedicated Rust query that pages with `Start::StartAfter(document_id)`. Kotlin generic search now exposes that cursor in int05. The merged Kotlin PR leaves Swift’s generic `documentList` binding to separate work.
- **Test the pinned SDK's generic document read and create route first.** Record an end-to-end failure before requesting any SDK change. If complete restore cannot be built with that route, request only the missing query capability; if legacy key derivation cannot be reproduced with the current wallet APIs, request only the missing derivation capability. Keep the txMetadata codec and sync orchestration in the Android wallet. The earlier encrypted-document work in [Platform #4277](https://github.com/dashpay/platform/pull/4277) was reverted by [#4279](https://github.com/dashpay/platform/pull/4279); [#4243](https://github.com/dashpay/platform/pull/4243) did not merge. Do not assume those APIs exist in the pinned AAR.

## Int05 mainnet cursor verification, 2026-12-14

[Platform #6779](https://github.com/dashpay/platform/pull/6779) merged on December 12. Wallet PR #1834 is open against `feat/kotlin-sdk-phase-2` and pins `org.dashj:dash-sdk-android:5.2.0-int05-20261214.014846-1`. The AAR used in the test had SHA-256 `84161c7ee3bce29112e65d59a35ac4509775af7e332d3de0b568d43d49bd8eff`, matching its Gradle module metadata. [PR #1834 build file](https://github.com/dashpay/dash-wallet/blob/02fcc61cf773f1b2503838f20d45dbae3c1da742/build.gradle#L20-L27)

An isolated arm64 Android app queried existing mainnet documents with the published AAR. The reference reader used the legacy 5.1.0 exclusive ID cursor. For each query, every int05 ID, owner, and timestamp matched the reference in order, with no repeated IDs.

| Query | Int05 result |
| --- | --- |
| One owner, `$updatedAt ASC`, limit 100 | 529 documents in pages of 100, 100, 100, 100, 100 and 29. |
| Owner and inclusive lower timestamp bound chosen to split a tie on a full page, limit 100 | 404 documents in five pages. Page one contained the first of three documents at its final timestamp. Page two returned both remaining peers. |
| One owner and one timestamp shared by nine documents, limit 1 | Nine single-document pages followed by an empty page. |

Start with `startAfter = null`. On each full page pass the last returned document’s base58 `$id` as `startAfter`, keeping the owner filter, timestamp bounds, order, and limit fixed. Stop on a short or empty page. The merged binding maps the ID to Rust’s exclusive cursor. [Kotlin search](https://github.com/dashpay/platform/blob/c8698098838296c0258d744b0d4150b5001d86ea/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/queries/PlatformQueries.kt#L1084-L1097) · [Rust cursor](https://github.com/dashpay/platform/blob/c8698098838296c0258d744b0d4150b5001d86ea/packages/rs-sdk-ffi/src/document/queries/search.rs#L231-L240)

The largest observed mainnet tie had nine documents. For the controlled 101-document case, the Android test created 101 distinct IDs and encrypted 101 version-1 protobuf memos with a test wallet at one timestamp. Its in-memory search fixture served the production reader pages of 100 and 1. The second request used the 100th ID. The wallet decryptor recovered all 101 memos exactly once in order. The live mainnet comparison exercises the SDK transport separately. [Controlled restore test](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt)

## Phase 2 testnet results, 2026-12-08

On an arm64 emulator, `Documents.search` and legacy `TxMetadata.get(ownerId)` returned the same three documents in ascending `$updatedAt` order. Their IDs, timestamps, key indices and encrypted bytes matched. The generic result wraps the page in a `documents` array and encodes `encryptedMetadata` as base64. The [instrumented test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericReadTest.kt) records the legacy IDs and ciphertext hashes so this comparison can be repeated with the Kotlin SDK alone.

A separate call with the same owner filter and sort, `limit = 1` and `startAt = 1`, returned `Internal error: start_at pagination is not yet implemented. Use limit instead.`

## Phase 2 pagination results, 2026-12-08

Both readers queried existing public `wallet-utils.txMetadata` documents on an arm64 Android emulator. The new reader used the pinned int04 AAR. The reference reader used legacy 5.1.0 `platform.documents.get` with the same owner and sort, passing the previous page’s last document ID to `DocumentQuery.Builder.startAfter`. These comparisons cover document retrieval. Decryption and import remain separate migration steps.

| Read-only check | Observed result |
| --- | --- |
| One mainnet owner, `$ownerId = owner`, `$updatedAt ASC`, limit 100, subsequent queries with `$updatedAt > lastTime` | Pages of 100, 100, 100, 100, 100 and 27. All 527 unique IDs matched the exclusive cursor in order. |
| Mainnet window starting at an existing timestamp, limit 100 | Three documents shared the final timestamp. The page included one of them. Advancing with `>` skipped the other two. |
| Mainnet owner with nine documents at one timestamp, limit 1 | `>=` returned the same first ID again. `>` skipped its eight peers. A separate equality query can recover a small tie group. If more than 100 documents share that timestamp, the equality query also reaches the page limit. This last case is inferred from the limit and index. The live tie fixture had nine documents. |
| Testnet owner query with limit 101 | Native error `limit 101 greater than max limit 100`. |
| Testnet attempts to advance within a tie using `$ownerId = owner AND $updatedAt = time AND $id > lastId` | Native index validation rejected the query, including with `$id` appended to the sort. A standalone `$id > lastId` query and an owner query with an `encryptionKeyIndex` range also failed index validation. The contract indexes `($ownerId, $updatedAt)`. |

These int04 results motivated the exclusive document-ID cursor delivered in int05. For a wallet still using int04, the verified fallback is an explicit paging loop using the legacy reader’s exclusive cursor.

## Running the read checks

Use an Android device with public testnet access for the first-page check and mainnet access for the pagination checks. At phase 2 commit `d0193cb31`, two other instrumentation sources (`DatabaseMigrationTest` and `SecurityGuardMultiThreadingTest`) fail to compile. This temporary Gradle init script compiles the Platform test directory for this invocation. The runner then selects the requested test class.

```sh
mkdir -p build
cat > build/txmetadata-tests.init.gradle <<'EOF'
gradle.beforeProject { p ->
    if (p.path == ':wallet') {
        p.plugins.withId('com.android.application') {
            p.androidComponents.finalizeDsl { dsl ->
                dsl.sourceSets.androidTest.java.setSrcDirs([p.file('androidTest/de/schildbach/wallet/service/platform')])
            }
        }
    }
}
EOF
./gradlew -I build/txmetadata-tests.init.gradle :wallet:connected_testNet3DebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=de.schildbach.wallet.service.platform.TxMetadataGenericReadTest \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataTestnet=true
```

To run the controlled 101-document fixture, use the same Gradle invocation with `-Pandroid.testInstrumentationRunnerArguments.class=de.schildbach.wallet.service.platform.sdk.TxMetadataTiedRestoreTest`. It needs no mainnet identity or funds.

To rerun the [pagination comparison and tie check](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataPaginationTest.kt), pass a mainnet identity with more than 100 documents and a mainnet owner/timestamp pair with at least two documents at the same millisecond. The comparison checks every ID and timestamp in order against the legacy cursor. The optional `txMetadataMainnetSince` argument selects an inclusive lower bound for a window that splits a tie between results 100 and 101.

```sh
./gradlew -I build/txmetadata-tests.init.gradle :wallet:connected_testNet3DebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=de.schildbach.wallet.service.platform.TxMetadataPaginationTest \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataMainnetOwner="$OWNER_ID" \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataTieOwner="$TIE_OWNER_ID" \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataTieMillis="$TIE_MILLIS"
```

## Int05 testnet write and legacy readback, 2026-12-15

The [Android round-trip test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericCreateTest.kt) uses a funded testnet debug wallet with a registered identity bound to the SDK. The wallet encrypts a synthetic transaction ID and memo with its legacy protobuf codec. Int05 submits the two key indices and the hex-encoded ciphertext through `DocumentTransactions.create`. The legacy 5.1.0 client fetches the confirmed ID from Platform. The test compares the owner, contract, indices and encrypted bytes, then checks the decrypted transaction ID and memo.

The published `5.2.0-int05-20261214.014846-1` AAR confirmed one document. The legacy wallet fetched and decrypted it during the write test and again by ID in a fresh instrumentation process. Both runs passed.

| Evidence | Value |
| --- | --- |
| Document ID | `HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s` |
| Testnet owner | `HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT` |
| Decrypted memo | `int05 generic txMetadata testnet round trip` |
| Decrypted transaction ID bytes (hex) | `cd5ad087feb668ab332fd164a637abfaa136cc02a0d0156202865d381b2688ac` |

To repeat the readback, use a debug testnet wallet restored from the same seed with the focused instrumentation APK installed. Set `SERIAL` to its ADB serial.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataGenericCreateTest \
  -e txMetadataWriteOwner HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT \
  -e txMetadataDocumentId HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

For a new fixture, run the same class with only `-e txMetadataPreflight true` to check the wallet binding, encryption and testnet balance. Then pass only `-e txMetadataWriteOwner "$OWNER_ID"` to spend testnet identity credits and submit one new document. The `TxMetadataRoundTrip` log reports the confirmed ID before the independent legacy read.

## Int05 metadata key derivation, 2026-12-15

Int05 native code and legacy Android 5.1.0 derived identical 32-byte AES keys for testnet document `HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s`. The test fetched the document by ID using int05, checked its owner and read `keyIndex = 4` and `encryptionKeyIndex = 1189635531` from its properties. For identity index 0 the full path was `m/9'/1'/5'/0'/0'/0'/4'/32769'/1189635531'`. Every component is hardened. [Device parity test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataKeyDerivationTest.kt)

| Check | Result |
| --- | --- |
| Public Kotlin `deriveIdentityKeyPair` | Its private key matched int05 native derivation at the identity slot ending in `4'`. It differed from the legacy metadata key. The Kotlin method takes the identity and key indices and returns private and public key data. |
| Full-path int05 native derivation | `platform_wallet_derive_ext_priv_key_from_mnemonic` matched `BlockchainIdentity.privateKeyAtPath` byte for byte after the two additional hardened children. |
| Live decryption | Using the native-derived bytes as the AES-256-CBC key, the test parsed the version-1 protobuf and recovered the exact memo and all 32 transaction ID bytes recorded above. |
| Synthetic seed | All eight comparisons passed. Mainnet (coin type 5) and testnet (coin type 1) each matched the legacy authentication keychain at index pairs `(0, 0)`, `(4, 7)`, `(4, 8)` and `(1, 7)`. |

The binding gap is in Kotlin. The published AAR exports the native full-path function. The device test called that export with JNA using the bound test wallet's mnemonic from SDK storage, and cleared its temporary buffers. For production, expose a wallet-scoped call taking the identity index and both document key indices through the SDK mnemonic resolver. The existing Rust derivation and generic document read/write APIs cover the tested wire format. [Published int05 sources, `PlatformWalletManager.kt` lines 894–924](https://central.sonatype.com/repository/maven-snapshots/org/dashj/dash-sdk-android/5.2.0-int05-SNAPSHOT/dash-sdk-android-5.2.0-int05-20261214.014846-1-sources.jar) · [Platform native derivation](https://github.com/dashpay/platform/blob/f10e5b9e35b75229e1062174bee3b151e0407fbe/packages/rs-platform-wallet-ffi/src/derivation.rs#L58-L102)

With the focused instrumentation APK and the same testnet debug wallet installed, run the read-only tests together. The synthetic comparison also runs by itself with the method selector `#syntheticSeedMatchesLegacyOnBothNetworks`.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataKeyDerivationTest \
  -e txMetadataKeyParity true \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

## Work list, in dependency order

### 1. Lock the compatibility contract and test fixtures

- [ ] Verify the legacy wallet-utils system contract (`7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm` on testnet and mainnet) on each supported network and its `keyIndex`, `encryptionKeyIndex`, `encryptedMetadata` fields, 32–4096-byte encrypted payload bound, and `($ownerId, $updatedAt)` index. Confirm that no contract change is needed for existing documents.
- [ ] Capture legacy-authored encrypted documents and the known plaintext as test fixtures, including version 0 CBOR, version 1 protobuf, multiple batches, nondefault key indices, and a restored wallet. Verify the exact hardened derivation path, key bytes, AES-256-CBC padding, payload header/IV layout, and txid byte order against the legacy implementation. Do this before replacing production reads.
- [x] Define the restore acceptance case: more than 100 documents, including more than 100 with the same `$updatedAt`, must all be fetched exactly once per sweep. A restart and a later update must not lose or duplicate metadata.

### 2. Prove the generic document route with the pinned SDK

- [x] Use the pinned AAR on testnet to fetch legacy-readable `wallet-utils.txMetadata` documents through `Documents.search`. Verify contract lookup, `$ownerId` filtering, `$updatedAt ASC` order, document IDs, key indices, `encryptedMetadata` bytes, and the actual FFI JSON shape. Compare IDs and payloads with the legacy client.
- [x] Create a testnet `txMetadata` document through generic `DocumentTransactions.create` using a legacy-compatible encrypted fixture. Confirm the owner, ciphertext and decrypted fields through the legacy client. [Testnet result](#int05-testnet-write-and-legacy-readback-2026-12-15)
- [x] Exercise the published AAR’s numeric `startAt`, timestamp ranges, ID range, and page limit. Compare a 101+ document history with an independent cursor and reproduce a timestamp boundary loss on a full page. See the pagination results above.
- [x] Exercise the restore pager on a controlled 101-document fixture with one `$updatedAt`. Verify two requests, the exclusive ID cursor, and every decrypted memo in order.
- [x] Compare the published int05 identity-slot API and native full-path derivation with the legacy keychain on both networks. Decrypt the confirmed testnet document with the native-derived key. [Key comparison results](#int05-metadata-key-derivation-2026-12-15)
- [x] Record the SDK gap. Generic search, create and native key derivation passed. The current complete restore uses the legacy decryptor. Removing that dependency through a public Kotlin wallet API requires the binding described above.

### 3. Request only SDK changes demonstrated by those tests

- [x] Expose an exclusive document-ID cursor for Kotlin generic search. [Platform #6779](https://github.com/dashpay/platform/pull/6779) merged and shipped in the tested int05 AAR.
- [ ] Request the wallet-scoped Kotlin/JNI metadata-key binding demonstrated above. Resolve the seed inside the SDK, limit derivation to the metadata subtree, and verify the same vectors and live document against the published binding.
- [ ] **If generic create or document JSON fails:** request the smallest signing, field-conversion, or byte-array fix shown by the test. A dedicated encrypted-document SDK API needs separate evidence that the wallet-owned codec cannot meet compatibility or security requirements.
- [ ] If a generic cursor change is made, test Swift `documentList` against that same native FFI and fix its numeric string-to-`UInt32` conversion where it prevents real document-ID pagination. Cover queries with and without a `whereClause`; no Swift app change is assumed here.

### 4. Publish and pin an SDK build only if a change is required

- [x] Verify the published int05 cursor across multiple full pages and within a timestamp tie. See the December 14 mainnet results.
- [x] Base the fix branch on wallet PR #1834, including its int05 pin and registration API adaptations.
- [ ] Verify the **published AAR**, not only Platform source, against each previously failing generic read/create, complete-restore, or key-vector test.
- [ ] If Swift changes, verify its package/build uses the matching native FFI before claiming Swift pagination is fixed.

### 5. Implement the Android txMetadata codec and document adapter

- [ ] Implement legacy-compatible decryption and decoding of version 0 CBOR and version 1 protobuf documents. Preserve all present metadata fields, especially memos, fiat exchange rates, tax/payment categories, service, sent time, and gift-card fields. Reject/record malformed or undecryptable documents without losing the rest of the page.
- [ ] Implement version 1 protobuf encoding, legacy AES-256-CBC envelope construction with a fresh IV, correct key indices, and document splitting so `encryptedMetadata` stays within the 4096-byte contract maximum. Keep encrypted content opaque to the Platform document API.
- [ ] Use SDK generic document create for the wallet-utils contract and parse/verify the confirmed document ID and revision. Define collision-free key-index allocation after restore; do not rely on the current `1 + local document count` when local records can be incomplete. Preserve legacy document ownership and network selection.
- [ ] Put SDK fetch/create and the codec behind a narrow wallet-side source so the sync logic can be tested without native code. Replace the debug probe's unsupported fetch with a real read-only compatibility check once the generic route has passed its tests.

### 6. Replace metadata restore and incremental sync in the wallet

- [x] Query the identity's `txMetadata` documents in `$updatedAt ASC` order and exhaust every result page using the continuation proven in section 2 or added in section 3. Use the timestamp only as a **between-sweep high-water mark**. Never advance it from an incomplete page or rely on a timestamp boundary that can skip tied documents.
- [ ] Reuse the existing document-ID deduplication, Room document records, local-change conflict handling, batched SDK-only transaction-row lookup, and metadata import path. Make page application and checkpointing restart-safe, including a full page of documents sharing one timestamp.
- [ ] Preserve the current overlap/recheck behavior for recent updates, but prove it cannot hide unprocessed documents. Add visible fetch totals and failure state so a partial restore is not reported as complete.
- [ ] Route the existing settings, worker, ticker, and on-demand refresh calls through the new source. Continue to honor wallet reset/cancellation and identity availability gates.

### 7. Replace publishing and retire the legacy dependency

- [ ] Route the existing metadata change queue and privacy/save settings through the new encoder and SDK document create. Preserve batching, progress, cancellation between documents, and retry behavior.
- [ ] Remove queued changes only after each corresponding document is confirmed and locally recorded. Handle a partial publish or ambiguous network result without silently dropping changes or creating duplicate metadata on retry.
- [ ] After read/write parity is proven, remove the legacy metadata calls and related `org.dashj.platform` types from these paths. Then complete the wider #1540/#1541 dependency-removal checks; txMetadata alone is one blocker, not the whole cutover.

### 8. Verification and rollout gate

- [ ] Cross-version tests: legacy Android write → new Android restore; new Android write → legacy Android read; app restart, seed restore, offline/retry, and >100-document pagination with timestamp ties. Include a live testnet document created by the old client.
- [ ] Test no plaintext metadata appears in Platform document properties, logs, or persisted query/debug output. Verify decryption failures do not prevent later pages from being fetched.
- [ ] Check Swift generic `documentList` with 101+ documents if this work changes the shared query FFI. Separately confirm any iOS txMetadata consumer can read documents written by the new Android codec before declaring cross-client write compatibility.
- [ ] Gate production cutover on a complete restore, decryption/field parity, safe partial-publish recovery, and a verified pinned SDK build. Open and track a Platform PR only for a demonstrated SDK gap; keep the Android work on the canonical `dashpay/dash-wallet` branch.

## Source anchors

- [Pinned Platform native search rejects `start_at`](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/rs-sdk-ffi/src/document/queries/search.rs#L199-L215); [Kotlin `Documents.search` forwards it](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/queries/PlatformQueries.kt#L1006-L1019).
- [Contact-request cursor implementation](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/rs-sdk/src/platform/dashpay/contact_request_queries.rs#L110-L175); [Swift generic `documentList` cursor conversion](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/swift-sdk/Sources/SwiftDashSDK/FFI/PlatformQueryExtensions.swift#L855-L975).
- [Wallet-utils `txMetadata` index](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/wallet-utils-contract/schema/v1/wallet-utils-contract-documents.json#L6-L18), [wallet legacy fetch](https://github.com/dashpay/dash-wallet/blob/d0193cb315f46affd6683cb320affa3abe7a3778/wallet/src/de/schildbach/wallet/service/platform/PlatformSyncService.kt#L1954-L1978), and [wallet branch SDK pin](https://github.com/dashpay/dash-wallet/blob/d0193cb315f46affd6683cb320affa3abe7a3778/build.gradle#L20-L28).
