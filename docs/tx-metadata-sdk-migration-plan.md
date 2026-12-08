# txMetadata migration plan for `feat/kotlin-sdk-phase-2`

**Updated:** 2026-12-08

**Target:** Replace `org.dashj.platform` txMetadata reads and writes with the pinned Kotlin SDK, preserve existing encrypted documents, and restore every document for an identity. This is the txMetadata work needed for [dash-wallet #1540](https://github.com/dashpay/dash-wallet/issues/1540) and [#1541](https://github.com/dashpay/dash-wallet/issues/1541).

**Status:** On `fix/tx-metadata-sdk-migration`, the pinned phase 2 SDK read 527 documents for one mainnet identity. A separate 100-document page split a timestamp shared by three documents. Complete SDK-only restore needs a generic document-ID cursor in `dashpay/platform`.

## Current state and decisions

- `feat/kotlin-sdk-phase-2` at `d0193cb315f46affd6683cb320affa3abe7a3778` pins `org.dashj:dash-sdk-android:5.2.0-int04-20261207.013613-1`. Its production metadata fetch and publish still call legacy `BlockchainIdentity.getTxMetaData` and `publishTxMetaData` in `PlatformSyncService`. The existing `SdkTxMetadataSource` supplies local default transaction rows; it does **not** fetch Platform metadata. The debug decrypt probe's production source throws `UnsupportedOperationException` because its earlier encrypted-document API never merged.
- The pinned SDK's generic `Documents.search(..., startAt: Int)` forwards to native `dash_sdk_document_search`, where any positive `start_at` fails with `start_at pagination is not yet implemented. Use limit instead.` The 100-document limit is **per generic query**. The current legacy metadata query also fetches one page at a time, so repeated timestamp-based sweeps may accumulate more than 100, but a full restore is not guaranteed when a page is full or many documents share `$updatedAt`.
- Contact requests use a different Rust query that pages with `Start::StartAfter(document_id)`; that does not make generic `Documents.search` paginated. Swift's generic `documentList` calls the same native search and converts its `startAfter`/`startAt` strings to a numeric `start_at`; it has the same generic-query limitation. This says nothing about any separate Swift contact-request sync path.
- **Test the pinned SDK's generic document read and create route first.** Record an end-to-end failure before requesting any SDK change. If complete restore cannot be built with that route, request only the missing query capability; if legacy key derivation cannot be reproduced with the current wallet APIs, request only the missing derivation capability. Keep the txMetadata codec and sync orchestration in the Android wallet. The earlier encrypted-document work in [Platform #4277](https://github.com/dashpay/platform/pull/4277) was reverted by [#4279](https://github.com/dashpay/platform/pull/4279); [#4243](https://github.com/dashpay/platform/pull/4243) did not merge. Do not assume those APIs exist in the pinned AAR.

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

**Decision.** Request an exclusive document-ID cursor for generic mobile search in `dashpay/platform`, using the existing Rust `Start::StartAfter` support. This is an SDK binding change. The deployed contract and Platform protocol already served the complete reference query. Upstream [`v5.2-dev` at the revision checked](https://github.com/dashpay/platform/blob/db8efadf7cbb3f39ab1bf036c1f2a9cac3349015/packages/rs-sdk-ffi/src/document/queries/search.rs#L201-L215) still rejects positive `start_at`. If the wallet needs complete retrieval before an updated AAR ships, it can explicitly loop with the legacy reader’s exclusive cursor, as exercised above. The current production wallet still uses the single-page legacy metadata helper.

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

To rerun the [pagination comparison and tie check](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataPaginationTest.kt), pass a mainnet identity with more than 100 documents and a mainnet owner/timestamp pair with at least two documents at the same millisecond. The comparison reports any difference from the legacy cursor, including an actual timestamp boundary loss.

```sh
./gradlew -I build/txmetadata-tests.init.gradle :wallet:connected_testNet3DebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=de.schildbach.wallet.service.platform.TxMetadataPaginationTest \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataMainnetOwner="$OWNER_ID" \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataTieOwner="$TIE_OWNER_ID" \
  -Pandroid.testInstrumentationRunnerArguments.txMetadataTieMillis="$TIE_MILLIS"
```

## Work list, in dependency order

### 1. Lock the compatibility contract and test fixtures

- [ ] Verify the legacy wallet-utils system contract (`7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm` on testnet and mainnet) on each supported network and its `keyIndex`, `encryptionKeyIndex`, `encryptedMetadata` fields, 32–4096-byte encrypted payload bound, and `($ownerId, $updatedAt)` index. Confirm that no contract change is needed for existing documents.
- [ ] Capture legacy-authored encrypted documents and the known plaintext as test fixtures, including version 0 CBOR, version 1 protobuf, multiple batches, nondefault key indices, and a restored wallet. Verify the exact hardened derivation path, key bytes, AES-256-CBC padding, payload header/IV layout, and txid byte order against the legacy implementation. Do this before replacing production reads.
- [x] Define the restore acceptance case: more than 100 documents, including more than 100 with the same `$updatedAt`, must all be fetched exactly once per sweep. A restart and a later update must not lose or duplicate metadata.

### 2. Prove the generic document route with the pinned SDK

- [x] Use the pinned AAR on testnet to fetch legacy-readable `wallet-utils.txMetadata` documents through `Documents.search`. Verify contract lookup, `$ownerId` filtering, `$updatedAt ASC` order, document IDs, key indices, `encryptedMetadata` bytes, and the actual FFI JSON shape. Compare IDs and payloads with the legacy client.
- [ ] Create a testnet `txMetadata` document through generic `DocumentTransactions.create` using a legacy-compatible encrypted fixture. Confirm it is owned by the expected identity and can be fetched and decrypted by the legacy client. Record any signing, schema, serialization, or payload-size failure.
- [x] Exercise the published AAR’s numeric `startAt`, timestamp ranges, ID range, and page limit. Compare a 101+ document history with an independent cursor and reproduce a timestamp boundary loss on a full page. See the pagination results above.
- [ ] Exercise the replacement cursor on a controlled fixture with more than 100 documents sharing one `$updatedAt`. Require every ID exactly once.
- [ ] Test existing wallet/mnemonic APIs against the legacy metadata-key vectors on both networks and multiple indices. The public `deriveIdentityKeyPair(walletId, identityIndex, keyIndex)` stops at an identity key slot; determine experimentally whether another existing route supplies the required hardened descendants.
- [ ] Write a short gap report: which generic read/create/derivation operations passed, which failed, and whether complete restore is possible without changing the SDK. Proceed with the existing SDK if all acceptance cases pass.

### 3. Request only SDK changes demonstrated by those tests

- [ ] **Confirmed pagination gap.** Submit a narrow Platform PR that exposes an exclusive document-ID cursor for generic search through an ABI-safe FFI/JNI/Kotlin addition. Map the ID to `DocumentQuery.start = Start::StartAfter(id)`. Preserve query order and use the last fetched document ID in query order for the next page. Test 0, 1, 100, 101, and 200+ results, tied timestamps, invalid cursors, and no duplicates or gaps.
- [ ] **If key derivation fails:** request a narrow wallet-scoped metadata-key derivation API through Rust/JNI/Kotlin. Keep seed and private-key handling in the SDK's resolver/security boundary; clear transient key material and do not log it. Require parity with the captured mainnet/testnet vectors.
- [ ] **If generic create or document JSON fails:** request the smallest signing, field-conversion, or byte-array fix shown by the test. A dedicated encrypted-document SDK API needs separate evidence that the wallet-owned codec cannot meet compatibility or security requirements.
- [ ] If a generic cursor change is made, test Swift `documentList` against that same native FFI and fix its numeric string-to-`UInt32` conversion where it prevents real document-ID pagination. Cover queries with and without a `whereClause`; no Swift app change is assumed here.

### 4. Publish and pin an SDK build only if a change is required

- [ ] If section 3 produces a Platform change, merge it, publish an Android AAR containing the matching native library and Kotlin bindings, and update the `dashSdkVersion` pin on this fix branch before merging into `feat/kotlin-sdk-phase-2`. Otherwise retain the current pin.
- [ ] Verify the **published AAR**, not only Platform source, against each previously failing generic read/create, complete-restore, or key-vector test.
- [ ] If Swift changes, verify its package/build uses the matching native FFI before claiming Swift pagination is fixed.

### 5. Implement the Android txMetadata codec and document adapter

- [ ] Implement legacy-compatible decryption and decoding of version 0 CBOR and version 1 protobuf documents. Preserve all present metadata fields, especially memos, fiat exchange rates, tax/payment categories, service, sent time, and gift-card fields. Reject/record malformed or undecryptable documents without losing the rest of the page.
- [ ] Implement version 1 protobuf encoding, legacy AES-256-CBC envelope construction with a fresh IV, correct key indices, and document splitting so `encryptedMetadata` stays within the 4096-byte contract maximum. Keep encrypted content opaque to the Platform document API.
- [ ] Use SDK generic document create for the wallet-utils contract and parse/verify the confirmed document ID and revision. Define collision-free key-index allocation after restore; do not rely on the current `1 + local document count` when local records can be incomplete. Preserve legacy document ownership and network selection.
- [ ] Put SDK fetch/create and the codec behind a narrow wallet-side source so the sync logic can be tested without native code. Replace the debug probe's unsupported fetch with a real read-only compatibility check once the generic route has passed its tests.

### 6. Replace metadata restore and incremental sync in the wallet

- [ ] Query the identity's `txMetadata` documents in `$updatedAt ASC` order and exhaust every result page using the continuation proven in section 2 or added in section 3. Use the timestamp only as a **between-sweep high-water mark**. Never advance it from an incomplete page or rely on a timestamp boundary that can skip tied documents.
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
