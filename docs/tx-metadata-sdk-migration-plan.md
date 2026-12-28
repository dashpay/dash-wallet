# txMetadata migration plan for `feat/kotlin-sdk-phase-2`

**Updated:** 2026-12-21

**Target:** Replace `org.dashj.platform` txMetadata reads and writes with the pinned Kotlin SDK, preserve existing encrypted documents, and restore every document for an identity. This is the txMetadata work needed for [dash-wallet #1540](https://github.com/dashpay/dash-wallet/issues/1540) and [#1541](https://github.com/dashpay/dash-wallet/issues/1541).

**Review status** — [PR #1859](https://github.com/dashpay/dash-wallet/pull/1859) is ready for review.
[Independent QA of eight Run 71 fixes](tx-metadata-run-71-retest.md) and durable SDK recovery remain open.
The branch includes [wallet PR #1834](https://github.com/dashpay/dash-wallet/pull/1834).
Both directions of Android compatibility passed on testnet. Restore uses int05
`startAfter`, wallet-derived keys and atomic Room imports. Publishing uses
`DocumentTransactions.create`. Both paths use the [managed SDK identity](#sdk-identity-and-key-selection-2026-12-17).
All [eight Run 71 engineering retests](tx-metadata-run-71-results-2026-12-20.md) passed.
[TM-21 remains blocked](#tm-21-single-document-recovery) because Platform #7214 rejects a batch of one.

## Verification summary

On 2026-12-19, wallet `3d91a570ad48f4c354e70080c7f98f0a9e1da3fb` passed the
unfiltered testnet debug unit suite and codec tests in 15m 16s. The SDK pin was
`5.2.0-int05-20261214.014846-1`. GitHub's build and check jobs passed on that revision.

| JVM suite | Discovered | Passed | Failed or errored | Skipped |
| --- | ---: | ---: | ---: | ---: |
| Wallet, 399 suites | 6,099 | 6,098 | 0 | 1 |
| txMetadata codec, 2 suites | 5 | 5 | 0 | 0 |
| Total | 6,104 | 6,103 | 0 | 1 |

The wallet total includes 133 passing tests in 21 suites with “metadata” in the name.
The existing [ignored blockchain sync test](../wallet/test/de/schildbach/wallet/util/viewModels/MainViewModelTest.kt#L367-L369)
was the only skip. The native bridge has no JVM tests. Reproduce from the wallet root with

```sh
./gradlew --no-configuration-cache --no-daemon --max-workers=4 --continue --console=plain \
  :wallet:test_testNet3DebugUnitTest --rerun :wallet:txmetadata-codec:test --rerun \
  :wallet:txmetadata-native:test
```

The device results below come from successive branch revisions. Each section identifies
the test conditions. Independent QA should record its own build and results.

| Cases | Engineering result | Remaining coverage |
| --- | --- | --- |
| [TM-01–05](#tm-01-through-tm-05-on-testnet-2026-12-19) | Legacy ↔ int05, restart and same-signed upgrade passed. Three saves added three documents. A clean reader restored all 52, with 71 unique document–transaction pairs and zero skips. | Manual UI with three confirmed transactions and an unrestricted Past scan. The instrumented run used two confirmed transactions and a synthetic third ID. |
| [TM-06, 08, 12](#tm-06-tm-08-and-tm-12-synthetic-gift-cards-2026-12-19) and [TM-07](#tm-07-weekly-scheduling-2026-12-19) | Filters, all 19 decoded fields, diagnostic privacy and scheduling passed, including the expired weekly interval. | Live protobuf and controlled CBOR passed. Archived CBOR with known plaintext is still unavailable. Room does not store `otherData`. |
| [TM-09–10](#tm-09-and-tm-10-edit-fixtures-2026-12-18) and [TM-11](#tm-11c-and-tm-11d-reset-and-wallet-isolation-2026-12-18) | Tied edits, edits during publish, [memo clearing and reset](#run-71-memo-clear-and-reset-2026-12-18), interruption between batches and fresh-wallet isolation passed. | TM-11d still needs a second registered owner with encrypted history. |
| [TM-13–16](#tm-13-through-tm-16-restore-rerun-2026-12-19) | Controlled pagination, interrupted imports, historical repair and isolated retries passed. | [Live pagination](#int05-mainnet-cursor-verification-2026-12-14) was verified separately. |
| [TM-17–20](#tm-17-through-tm-20-on-testnet-2026-12-19) and TM-21 | TM-17–19 completed once per batch. TM-20 kept four edits and the journal pending after a completed lookup found no match. | TM-20 verified safe retention only. TM-21 requires [single-document recovery](https://github.com/HashEngineering/dash-wallet-qa/blob/fb54d24aeab5c812aa4193e3022221f6d29d5c6e/docs/missing-kotlin-sdk/document-create-replay/dash-wallet.md) and wallet integration. Older hash-only journals still need a positive match. |

## Current state and decisions

- Restore fetches all matching `wallet-utils.txMetadata` documents before importing any of them. A failed page propagates to the caller, so that attempt cannot advance the stored timestamp. A later incremental sweep keeps the existing inclusive lower bound and recent-update overlap. Fresh restores start at zero.
- Restore uses `SdkTxMetadataKeys.withKey` and the wallet envelope decoder. The wallet owns the metadata model, version 0 CBOR mapping and version 1 protobuf schema in the [codec module](../wallet/txmetadata-codec). The separate `SdkTxMetadataSource` supplies local transaction rows for the importer. [Restore reader](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueries.kt)
- Contact requests use a dedicated Rust query that pages with `Start::StartAfter(document_id)`. Kotlin generic search now exposes that cursor in int05. The merged Kotlin PR leaves Swift’s generic `documentList` binding to separate work.
- **Test the pinned SDK's generic document read and create route first.** Record an end-to-end failure before requesting any SDK change. If complete restore cannot be built with that route, request only the missing query capability; if legacy key derivation cannot be reproduced with the current wallet APIs, request only the missing derivation capability. Keep the txMetadata codec and sync orchestration in the Android wallet. The earlier encrypted-document work in [Platform #4277](https://github.com/dashpay/platform/pull/4277) was reverted by [#4279](https://github.com/dashpay/platform/pull/4279); [#4243](https://github.com/dashpay/platform/pull/4243) did not merge. Do not assume those APIs exist in the pinned AAR.

## Int05 mainnet cursor verification, 2026-12-14

[Platform #6779](https://github.com/dashpay/platform/pull/6779) merged on December 12. At the time of this check, wallet PR #1834 was open against `feat/kotlin-sdk-phase-2` and pins `org.dashj:dash-sdk-android:5.2.0-int05-20261214.014846-1`. The AAR used in the test had SHA-256 `84161c7ee3bce29112e65d59a35ac4509775af7e332d3de0b568d43d49bd8eff`, matching its Gradle module metadata. [PR #1834 build file](https://github.com/dashpay/dash-wallet/blob/02fcc61cf773f1b2503838f20d45dbae3c1da742/build.gradle#L20-L27)

An isolated arm64 Android app queried existing mainnet documents with the published AAR. The reference reader used the legacy 5.1.0 exclusive ID cursor. For each query, every int05 ID, owner, and timestamp matched the reference in order, with no repeated IDs.

| Query | Int05 result |
| --- | --- |
| One owner, `$updatedAt ASC`, limit 100 | 529 documents in pages of 100, 100, 100, 100, 100 and 29. |
| Owner and inclusive lower timestamp bound chosen to split a tie on a full page, limit 100 | 404 documents in five pages. Page one contained the first of three documents at its final timestamp. Page two returned both remaining peers. |
| One owner and one timestamp shared by nine documents, limit 1 | Nine single-document pages followed by an empty page. |

Start with `startAfter = null`. On each full page pass the last returned document’s base58 `$id` as `startAfter`, keeping the owner filter, timestamp bounds, order, and limit fixed. Stop on a short or empty page. The merged binding maps the ID to Rust’s exclusive cursor. [Kotlin search](https://github.com/dashpay/platform/blob/c8698098838296c0258d744b0d4150b5001d86ea/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/queries/PlatformQueries.kt#L1084-L1097) · [Rust cursor](https://github.com/dashpay/platform/blob/c8698098838296c0258d744b0d4150b5001d86ea/packages/rs-sdk-ffi/src/document/queries/search.rs#L231-L240)

The largest observed mainnet tie had nine documents. The December 14 fixture created 101 distinct IDs and encrypted 101 version-1 protobuf memos with a test wallet at one timestamp. Its in-memory search fixture served the production reader pages of 100 and 1. The second request used the 100th ID. The wallet decryptor recovered all 101 memos exactly once in order. The live mainnet comparison exercises the SDK transport separately. [Controlled restore test](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt)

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

The [Android round-trip test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericCreateTest.kt) uses a funded testnet debug wallet with a registered identity bound to the SDK. For this initial fixture, the wallet encrypted a synthetic transaction ID and memo with its legacy protobuf codec. Int05 submits the two key indices and the hex-encoded ciphertext through `DocumentTransactions.create`. The legacy 5.1.0 client fetches the confirmed ID from Platform. The test compares the owner, contract, indices and encrypted bytes, then checks the decrypted transaction ID and memo.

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
  -e txMetadataDocumentId HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

For a new fixture, choose a fresh UUID and pass `-e txMetadataRun "$RUN" -e txMetadataWriteOwner "$OWNER_ID" -e txMetadataPreflight true`. This checks the SDK wallet binding, key selection, testnet balance and existing history without spending credits. Remove the preflight flag to publish once. Keep the UUID. To read the result again, use `-e txMetadataRun "$RUN" -e txMetadataDocumentId "$DOCUMENT_ID"`. The `TxMetadataRoundTrip` log reports the confirmed ID before the independent legacy read.

## Int05 metadata key derivation, 2026-12-15

Int05 native code and legacy Android 5.1.0 derived identical 32-byte AES keys for testnet document `HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s`. The test fetched the document by ID using int05, checked its owner and read `keyIndex = 4` and `encryptionKeyIndex = 1189635531` from its properties. For identity index 0 the full path was `m/9'/1'/5'/0'/0'/0'/4'/32769'/1189635531'`. Every component is hardened. [Device parity test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataKeyDerivationTest.kt)

| Check | Result |
| --- | --- |
| Public Kotlin `deriveIdentityKeyPair` | Its private key matched the legacy identity slot ending in `4'`. The metadata key is two hardened levels deeper. The Kotlin method takes the identity and key indices and returns private and public key data. |
| Full-path int05 native derivation | `platform_wallet_derive_ext_priv_key_from_mnemonic` matched `BlockchainIdentity.privateKeyAtPath` byte for byte after the two additional hardened children. |
| Live decryption | Using the native-derived bytes as the AES-256-CBC key, the test parsed the version-1 protobuf and recovered the exact memo and all 32 transaction ID bytes recorded above. |
| Synthetic seed | On each network, the legacy reference derives four (key, encryption) pairs at identity 0 and the pair `(4, 7)` at identity 3. The test checks all ten keys and verifies that each key buffer is cleared after use. |

Android can implement this with the Key Wallet Helpers already shipped in int05. Swift’s `KeyDerivation.getIdentityAuthenticationPath` calls `platform_wallet_identity_authentication_path`. The wallet adapter calls the same export, appends `/32769'/<encryptionKeyIndex>'`, and passes the full path to `platform_wallet_derive_ext_priv_key_from_mnemonic`. It also calls the export behind Swift’s `Mnemonic.walletId(for:network:)` to check the resolved phrase belongs to the requested wallet. [QA helper inventory](https://github.com/HashEngineering/dash-wallet-qa/blob/7a3343d787a4bb5522cca8098ab6c552e1ebb7db/docs/missing-kotlin-sdk/keywallet-helpers/kotlin-sdk.md#L12-L25) · [Swift identity path](https://github.com/dashpay/platform/blob/f10e5b9e35b75229e1062174bee3b151e0407fbe/packages/swift-sdk/Sources/SwiftDashSDK/KeyWallet/KeyDerivation.swift#L13-L21) · [Native full-path derivation and identity path](https://github.com/dashpay/platform/blob/f10e5b9e35b75229e1062174bee3b151e0407fbe/packages/rs-platform-wallet-ffi/src/derivation.rs#L58-L139) · [Swift wallet ID](https://github.com/dashpay/platform/blob/f10e5b9e35b75229e1062174bee3b151e0407fbe/packages/swift-sdk/Sources/SwiftDashSDK/KeyWallet/Mnemonic.swift#L35-L48)

`SdkTxMetadataKeys.withKey` takes the wallet ID, network, identity index, and both document indices. Its JNI adapter asks the SDK mnemonic resolver for the bound wallet’s UTF-8 bytes and clears temporary buffers. The caller receives the 32-byte key for the duration of a callback. The adapter checks the SDK pin because Platform returns a C struct by value. Recheck its ABI and rerun the parity tests when updating the AAR. [Wallet helper](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataKeys.kt) · [Wallet JNI adapter](../wallet/txmetadata-native/jni/tx_metadata_key.c)

The device tests also cover a resolver returning another wallet’s phrase and a resolver throwing after writing to its output buffer. With the focused instrumentation APK and the same testnet debug wallet installed, run the read-only tests together. The synthetic comparison also runs by itself with the method selector `#syntheticSeedMatchesLegacyOnBothNetworks`.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataKeyDerivationTest \
  -e txMetadataKeyParity true \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

## Restore field parity, 2026-12-15

The production reader checks the bound SDK wallet manages the document owner. It uses the document’s key indices to derive the key and reads the clear version byte, 16-byte IV and AES-CBC ciphertext. Version 0 decodes a CBOR list and version 1 decodes a protobuf batch. A malformed document is skipped by ID. A wallet binding or key resolver failure aborts the sweep before the caller imports any rows or advances its checkpoint. [Restore reader](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueries.kt) · [Envelope decoder](../wallet/txmetadata-codec/src/main/kotlin/org/dash/wallet/txmetadata/TxMetadataCodec.kt)

| Android check | Result |
| --- | --- |
| Controlled legacy-format documents | The int05 restore decoded 50 CBOR and 51 protobuf documents with identical timestamps, across pages of 100 and 1. All 105 items matched `BlockchainIdentity.decryptTxMetadata` in document and item order. Documents 100 and 101 each contained all 19 fields in one item plus sparse items. Checks include transaction ID byte order, timestamp, exchange rate, currency, gift-card fields, the nested map, and absent versus explicitly empty values. For an explicitly encoded timestamp of zero, both readers report an absent timestamp in CBOR and a present zero in protobuf. [Fixture](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt) |
| Existing testnet protobuf document | The production restore query and the legacy reader independently fetched and decoded `HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s`. The complete item matched, including the known memo and transaction ID. The readback command above uses the confirmed document ID. [Live comparison](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericCreateTest.kt) |
| Failure handling | A truncated envelope left the following valid document readable. An unavailable wallet key propagated as a restore failure. A malformed final row on a full page still supplied the exclusive ID cursor for the next page. [Paging tests](../wallet/test/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueriesTest.kt) |

## Legacy testnet write and fresh int05 seed restore, 2026-12-16

The [Android integration test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataLegacySeedRestoreTest.kt) called the legacy 5.1.0 `BlockchainIdentity.publishTxMetaData` with one synthetic version 1 protobuf item. Int05 found the document by its unused encryption index. The legacy client fetched it by ID, checked the owner, contract, revision, key indices and identical encrypted bytes, then decrypted it. A later read-only lookup found the same single document.

| Testnet evidence | Value |
| --- | --- |
| Document | `8HGEhourcqUXEtPskpWKFtZtVbXvzV1wPh7vH8XjHoaG` |
| Owner | `HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT` |
| Fixture run | `1d862603-48dc-467b-9612-aeb916d6476b` |
| Identity, root key and encryption indices | 0, 4 and 964630417 |
| SDK | `5.2.0-int05-20261214.014846-1` |

On a disposable read-only emulator copy, the test ran in a new process with the previous SDK database and encrypted SDK store set aside inside the app sandbox. The legacy wallet stayed intact. The test required zero loaded SDK wallets, bound the legacy seed locally and verified that the identity was absent before int05 discovered it from index zero. No mnemonic or private key was passed through ADB. The production reader started at timestamp zero, and the production importer and metadata provider used an empty, isolated Room database. The test suppressed icon downloads.

We published the fixture once. Two fresh restores in separate app processes each applied 14 documents, skipped none and left the outgoing queue empty. All 132 focused JVM tests and four Android regression tests passed, including the 101-document timestamp tie case.

Both readers matched the complete expected protobuf, including presence bits. The 19 fields cover the transaction ID, sent timestamp, memo, rate, currency, tax category, service, icon URL, card number, PIN, merchant name, original price, barcode value and format, merchant URL, `otherData` map, order, challenge and index. The test also checked transaction ID byte order, the full document row, the UI transaction fields, the gift card and an empty outgoing queue. Android decodes `otherData` but has no Room column for it. The test verified that map before import.

To repeat the restore, use a disposable testnet installation with the same legacy wallet and empty int05 stores. The test fails if an SDK wallet is already loaded. With the focused test APK installed, use the recorded fixture to avoid spending credits.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataLegacySeedRestoreTest \
  -e legacyPhase restore -e legacyRun 1d862603-48dc-467b-9612-aeb916d6476b \
  -e legacyOwner HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT \
  -e legacyDocument 8HGEhourcqUXEtPskpWKFtZtVbXvzV1wPh7vH8XjHoaG \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

For a new fixture, use `legacyPhase publish` with a fresh UUID and the funded testnet owner at identity index zero. Only that phase submits a document. If the outcome is ambiguous, use `legacyPhase lookup` with the same UUID and owner to look up the original submission. Use the returned document ID for the restore phase.

## Atomic restore after process death, 2026-12-16

The [restart test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataRestoreRestartTest.kt) supplies 101 decoded documents with the same old timestamp to the [production importer](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataRestore.kt). It uses the installed testnet wallet’s Room database and metadata provider. Document 51 contains four distinct transactions. The other documents each contain one. The test kills the app process after the second record in document 51, once it has also observed the corresponding memo and gift card. A separate instrumentation invocation checks that the PID changed and resumes the interrupted restore. This test requires no network or funds.

| Run | State after process death | Next restore |
| --- | --- | --- |
| Original import logic | 52 records, including two rows and two gift cards from document 51 | The wallet skipped the incomplete document and applied the last 50 documents. Two changes remained missing. |
| Fixed APK installed over that database | 102 records after the original retry | The wallet applied just the two missing transactions. |
| Fixed import logic, fresh run | 50 committed records, no rows or gift cards from document 51, original visible memos intact | The wallet applied all 54 remaining items. A second inclusive sweep wrote zero records. |

Both successful runs verified all 104 transaction IDs, document IDs, memos, services, sent times and four gift cards. A newer local memo won over its remote value. The original queue row kept its ID, timestamp and value, and the remote memo remained in document history.

The [document DAO](../wallet/src/de/schildbach/wallet/database/dao/TransactionMetadataDocumentDao.kt) rechecks the stored transaction IDs inside the same Room transaction as the metadata, gift cards and document records. SDK prefetch runs before those transactions. New icon downloads start after commit. Only committed records contribute to the timestamp used for the next inclusive query. The [cancellation test](../wallet/test/de/schildbach/wallet/service/platform/TxMetadataRestoreTest.kt) also checks rollback when the interrupted document has a later timestamp. The [one-time history scan](#one-time-history-scan-2026-12-16) brings older partial documents back into this import path.

To repeat on a **disposable, empty testnet install**, disable automatic publishing and install both focused debug APKs from the read checks above. Set `SERIAL` to the emulator serial. The first command should report a process crash. The second must pass and validates the recorded interruption point. Keep the app data between invocations.

```sh
RUN=$(uuidgen)
for PHASE in interrupt verify
do
  adb -s "$SERIAL" shell am instrument -w \
    -e class de.schildbach.wallet.service.platform.TxMetadataRestoreRestartTest \
    -e restorePhase "$PHASE" -e restoreRun "$RUN" \
    hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
done
```

## One-time history scan, 2026-12-16

The first [restore](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataRestore.kt) for each identity on this build starts at timestamp zero, even if the database already contains newer records. It uses the existing paginated SDK read. A fresh wallet already reads from zero, so the repair adds no second fetch. Periodic sync and post-publish refresh share a mutex. The wallet records completion in DataStore for that identity after the import finishes. A failed fetch, cancellation or process death before completion leaves the scan eligible for retry. Subsequent restores use the inclusive timestamp and the existing ten-minute overlap for recent updates.

The importer checks each document and transaction ID before writing. Historical items outside the normal window fill gaps in the wallet, newest first. They preserve populated wallet fields and check newer queued edits, including intentional clears. The document table keeps the remote values for comparison. Repair does not enqueue a publish or reset the timestamp. The older local re-merge has a separate completion marker.

The [device test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataRescanTest.kt) supplies decoded fixtures to the production importer on a disposable testnet wallet. It starts with one of four items stored and another document dated a day later. On December 16 the process was killed after inserting the first missing item. The next process found just the original historical row, retried from zero and wrote exactly the three missing records. The third process started at the newer timestamp and wrote zero records. A second identity still requested history from zero. The original queued memo deletion kept its row ID and timestamp. The local memo, gift-card merchant and newer service remained intact while missing fields were restored.

The 101-document restart fixture also passed on this build. The 62 focused JVM tests passed, including cancellation, a failed page followed by concurrent refreshes, and normal updates after historical repair.

With the focused APKs installed on an empty disposable testnet emulator and automatic publishing disabled, use the same run ID for all three invocations. The interrupt phase deliberately kills the process. Both subsequent phases must pass.

```sh
RUN=$(uuidgen)
for PHASE in interrupt repair verify
do
  adb -s "$SERIAL" shell am instrument -w \
    -e class de.schildbach.wallet.service.platform.TxMetadataRescanTest \
    -e rescanPhase "$PHASE" -e rescanRun "$RUN" \
    hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
done
```

## Restore progress and page failures, 2026-12-16

**Transaction metadata** settings and **Tools → Network Monitor** show the same [restore status](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataRestoreStatus.kt). The wallet shows the requested page and fetched count while downloading, then the number of encrypted documents checked and the number of pending documents committed. Applied counts advance only after a Room transaction returns. A multi-item document counts once. The total fetched can exceed the total applied because an inclusive read can return records that are already present.

The [status message](../wallet/src/de/schildbach/wallet/ui/TxMetadataRestoreMessage.kt) distinguishes a failed request, an interrupted attempt, unreadable documents and a successful restore. Completion requires the last page, decryption, import and any required rescan marker write to finish. Skipped documents produce an incomplete result. The in-memory status survives reopening the screen and clears on wallet reset. Publishing and blockchain sync report their own results.

The [Android fixture](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt) uses 101 encrypted legacy documents with one timestamp. It injects the page responses and uses the real pager, wallet decryptor, importer, isolated Room tables and Android string resources. The test substitutes the transaction provider to keep synthetic rows and icon URLs out of the installed wallet.

| Attempt | Fetched | Applied | Result |
| --- | ---: | ---: | --- |
| Page two fails | 100 | 0 | Failed on page 2. No Room document rows and no rescan completion marker. |
| Retry from zero | 101 | 101 | Complete after both pages and all document commits. |

A separate emulator check used simulated status values on the real Compose settings screen. Android accessibility reported the page-two progress text, the failed-page message, the 50-of-101 import count and the final 101-of-101 totals. The completion label was absent in all three earlier states. Both Android fixture tests and 113 focused JVM tests passed.

Run `TxMetadataTiedRestoreTest` with the focused instrumentation setup in [Running the read checks](#running-the-read-checks). The [restore tests](../wallet/test/de/schildbach/wallet/service/platform/TxMetadataRestoreTest.kt) also check a failed incremental refresh after a previous success, cancellation during import, unreadable documents and failure to save the marker.

## Unreadable document recovery, 2026-12-16

The [restore coordinator](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataRestore.kt) now saves an identity-specific set of unreadable document IDs in DataStore. It records new IDs before the first Room commit, so a crash after importing a newer document cannot hide an older gap. After all document transactions finish, one DataStore edit removes recovered IDs and records the latest scanned timestamp. A failed page still aborts the sweep. A key resolver failure also aborts, since it can affect the entire wallet.

The earlier boolean completion marker did not contain skipped IDs. Each identity gets one history scan on upgrade to the new checkpoint. Even if every payload is unreadable, a valid Platform `$updatedAt` advances the next inclusive query window. The existing ten-minute overlap still applies to recent history.

On each subsequent sync the [reader](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueries.kt) skips an individual lookup only when it successfully parsed the journaled document from a search page. A malformed row still advances the cursor and counts for duplicate detection. For each missing or malformed journaled row, the reader makes one int05 `documents.fetch` request against the same contract and document type, checks the returned ID and owner, and uses the normal decoder and importer. A missing, mismatched or malformed response stays pending. Recovered historical data only fills gaps. The wallet shows an incomplete restore while any IDs are outstanding. A permanently unreadable ID costs at most one extra lookup per sweep.

**Equal timestamps.** A lookup that repairs a malformed search row fills its original cursor position, including at a page boundary. If a tied document remains unreadable, the wallet saves the ordered IDs of that timestamp group with the owner's retry journal before importing any rows. A later sweep can use that order even after the group leaves the search window. The wallet removes the order when the group has no outstanding retries. The journal contains no memo or card data.

A recovered successor can replace values still matching the earlier tied document. The wallet compares each field separately, keeps currency and rate together, and matches gift cards by index. Queued edits, changed local values and fields supplied by later documents take precedence.

Older retry journals contain no cursor order. If a document is already outside the search window and its position is unknown, an existing memo or clear at the same timestamp takes precedence. The wallet still records the recovered document.

The [Room regression tests](../wallet/test/de/schildbach/wallet/service/platform/TxMetadataRestoreTest.kt) cover an earlier note recovered after a clear, a later replacement recovered outside the window, a legacy journal and a queued local edit. The [query tests](../wallet/test/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataQueriesTest.kt) cover recovery at the boundary between rows 100 and 101.

The [Android fixture](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt) used controlled SDK responses, a real encrypted legacy batch, the int05 key helper, DataStore and an isolated on-disk Room database. Four separate emulator processes used the same run ID. The oldest two documents had invalid base64 and a truncated envelope respectively. Only the second became readable.

| Process | Query lower bound (ms) | ID lookups | Outstanding IDs | Stored rows |
| --- | ---: | ---: | ---: | ---: |
| Initial scan | 0 | 0 | 2 | 1 |
| One lookup fails offline, a newer document arrives | 1780086400000 | 2 | 2 | 2 |
| Previously truncated document decodes | 1780086400001 | 2 | 1 | 3 |
| Only the permanently malformed ID remains | 1780086400001 | 1 | 1 | 3 |

Run the full `TxMetadataTiedRestoreTest` class for the same checks with a database reopen between steps. To force fresh processes after installing the focused instrumentation APK, use the following commands on a disposable testnet emulator.

```sh
RUN=$(uuidgen)
for STEP in 0 1 2 3; do
  adb -s "$SERIAL" shell am force-stop hashengineering.darkcoin.wallet_test
  adb -s "$SERIAL" shell am instrument -w \
    -e class 'de.schildbach.wallet.service.platform.sdk.TxMetadataTiedRestoreTest#retriesUnreadableDocumentsOutsideTheWindow' \
    -e retryRun "$RUN" -e retryPhase "$STEP" \
    hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
done
```

## Production publisher and legacy testnet readback, 2026-12-15

The production writer derives each batch’s key using `SdkTxMetadataKeys.withKey`, encrypts the version 1 protobuf with a fresh IV, and submits the indices and ciphertext through int05 `DocumentTransactions.create`. The Android instrumentation test called this writer with a synthetic transaction and received document **`J8PEf3Zcdpb6bVFcVa6LXye763J6bvdRYqPVRmeCQoM4`**. [Publisher](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataPublisher.kt)

The legacy client queried the confirmed document ID on testnet for owner `HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT`. It checked the wallet-utils contract, revision 1 and version byte, then decrypted the item with `BlockchainIdentity.decryptTxMetadata`. The complete protobuf matched the submitted fixture, including the transaction ID, memo, timestamp `1780000000000`, rate `42.125`, currency `USD`, service `testnet`, and `otherData.fixture = int05-publisher`. The production restore independently returned the same item. [Round-trip test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericCreateTest.kt)

Repeat the readback using the testnet wallet for that owner and the confirmed document ID.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataGenericCreateTest \
  -e txMetadataDocumentId J8PEf3Zcdpb6bVFcVa6LXye763J6bvdRYqPVRmeCQoM4 \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

The queue records the ciphertext hash and source row IDs and timestamps before each create. After confirmation it acknowledges that batch. After a lost response or restart it checks the owner’s documents for the recorded hash. A definite `NOT_SENT` response permits a retry. If delivery is uncertain and the document never appears, publishing for that owner stays on hold. The initial live test exercised the writer and both readers directly. The full WorkManager recovery test below also exercised the queue on testnet. [Queue journal](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataPublishJournal.kt)

## Full queue recovery after process death, 2026-12-15

The first test exposed a cold-start race. WorkManager resumed its persisted request before the in-memory identity was ready, returned “only saved 0 of 4,” and marked the request failed. All four Room rows and the first submission’s journal survived. After the fix, rescheduling that retained queue once produced exactly one copy of each fixture document. The Past upload now loads the stored identity and waits for SDK wallet binding when needed before scanning transactions or reconciling the queue. [Worker entry point](../wallet/src/de/schildbach/wallet/service/platform/PlatformSyncService.kt)

A fresh run on the fixed build used four synthetic Room changes for two transaction IDs. Each transaction had a memo, service and timestamp. The two 2,200-character memos forced separate encrypted documents. The settings publish operation enqueued WorkManager request `0f92484a-9159-4afa-9182-743eb1e0f4c4`.

| Point in the run | Observed on the testnet emulator |
| --- | --- |
| First create returned | The debugger stopped at entry to Room’s `removeSnapshot`, in the publisher’s confirmation callback. The host force-stopped the wallet at that instruction. |
| With the wallet process stopped | All four rows were still in SQLite. DataStore recorded only rows 5 and 6 with their original timestamps, and ciphertext SHA-256 `6039719c139d265df5bb20bfd7e61b3368456f1ec09bb406d6e92a20cec2a931`. |
| After restart | The same work UUID reached `SUCCEEDED`. The queue and journal were empty. The owner’s document list gained exactly two IDs. A further read-only verification in a fresh process found the same result. |
| First batch | `HGmR9RhKY53SnbiPbLV7nvhrzoiHF7gKdV9XZXWtRhEd` matched the pre-kill ciphertext hash. Its transaction ID occurred once, and the decrypted protobuf matched the first fixture. |
| Second batch | `7xNxwcZb8pqG6hsWBJkHq9Da4WD5fQfE2bXHXeCGYLoL` contained the second fixture exactly once. |

To repeat, install matching testnet debug and instrumentation APKs on a disposable funded wallet with automatic metadata publishing disabled and an empty change queue. The runner uses `adb` and a JDK’s `jdb` from PATH (or the `ADB` and `JDB` environment variables). Each successful run spends testnet credits on two documents. It uses a synthetic transaction history cutoff to exclude existing wallet transactions, and the stopped-process checkpoint reads only the test queue and its journal.

```sh
python3 scripts/test-tx-metadata-queue.py --serial "$SERIAL" --owner "$TESTNET_OWNER"
```

The submit instrumentation ends when the host kills the process. The verification instrumentation observes the original work UUID and reads Platform without enqueuing work. This covers a confirmed submission whose local acknowledgement was interrupted. The offline test below covers a failure during the SDK’s initial contract read. [Host runner](../scripts/test-tx-metadata-queue.py) · [Queue assertions](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataQueueRecoveryTest.kt) · [Stopped-process checkpoint](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataQueueCheckpoint.kt)

## Offline submission and reconnect, 2026-12-15

On the original branch, taking the wallet offline at entry to int05 `DocumentTransactions.create` left all four Room changes and the journal intact. WorkManager marked the request failed. After reconnect, the owner’s complete document ID set still matched its pre-submit baseline. The contract fetch failed before the SDK built or signed the document.

On the fixed build, the host paused the real SDK create after the queue had journaled its first batch, disabled Wi-Fi and cellular data, verified Android had no active default network, and resumed the call. While still offline, the original request was enqueued for retry, all four rows retained their original IDs and values, and the past-save checkpoint was unchanged.

| Reconnect evidence | Result |
| --- | --- |
| WorkManager request | `30c113db-c032-4dd7-8db4-c3c301dc1c3f` reached `SUCCEEDED` after connectivity returned. Room and the pending journal were empty. |
| Offline ciphertext | SHA-256 `a305864970516d04b9bce0506a40d8f6a16f59c87b59584cdae0459f9e80dd38` was absent from the owner’s history. |
| First confirmed document | `21WH2HSbERVbxtBmAJaV7yFGNH8hNe7hEVyLj1t1JAFL` |
| Second confirmed document | `9yGGvjcBDojNnw4WzMdvCZWSBchfbjbZAqnDMKL12AdJ` |

The owner gained exactly these two document IDs. Each synthetic transaction appeared once, and its decrypted protobuf matched the expected transaction ID, timestamp, memo and service. The verification phase reads the owner’s full history and never enqueues work. [Device assertions](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataQueueRecoveryTest.kt)

Int05 reported `PlatformWallet.Generic(99)` and `MAYBE_SENT` for the failed contract read. Rust labels that read before constructing the document and gives errors from the later put a different outer message. The wallet recognizes the exact native contract-fetch stage, including address exhaustion, on the verified int05 and int06 builds. Other SDK versions use the SDK’s typed retryable `NOT_SENT` result. An ambiguous put or lost receipt retains its journal until the ciphertext is found. A journal left by an older build contains no failure-stage evidence. [Rust contract read](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/rs-platform-wallet/src/wallet/identity/network/document.rs#L229) · [Rust put failure](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/rs-platform-wallet/src/wallet/identity/network/document.rs#L309) · [Wallet adapter](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataPublisher.kt)

To repeat, use the same disposable funded testnet setup as the process-death test and an emulator or USB adb connection that stays connected with both radios disabled. The runner restores the radio settings before it verifies the completed request.

```sh
python3 scripts/test-tx-metadata-queue.py --serial "$SERIAL" --owner "$TESTNET_OWNER" --offline
```

## Disconnect during the signed broadcast, 2026-12-15

The test relay intercepts the complete signed `broadcastStateTransition` gRPC request from the production WorkManager publisher. In the accepted case it forwards the bytes to a testnet DAPI node over TLS and closes the wallet connection before returning a response. In the missing case it cuts the wallet connection before forwarding those bytes. It restores the wallet’s DAPI connection only after int05 reports `MAYBE_SENT` and the test observes the original journal and four pending Room rows.

On the fixed build, the node acknowledged the first signed request with HTTP 200 and gRPC status 0. Its response never reached the wallet. After reconnect the original WorkManager request `966cdedf-bd35-42aa-9d58-5ea1381a5701` reached `SUCCEEDED`. A fresh process found an empty queue and journal, and exactly two additional owner documents. The first ciphertext matched the durable journal hash. Both decrypted protobufs matched their queued changes, each occurring once.

| Accepted run, batch | Testnet document ID |
| --- | --- |
| First, response lost | `ARy3dANbMM6RcBoQqGPSpHv5S3QnEqrKNfAXuWfj7aCj` |
| Second, published after reconciliation | `Ho6DNbbBRBhHH64Nqi2Yq5q6CWnqBsbqMhJzqHnJhFJj` |

In the missing run, int05 returned the same `MAYBE_SENT` verdict. After reconnect, request `2287f55e-8c9f-464f-8ec2-707fc9437954` completed an owner-history lookup and scheduled another check. The test independently fetched the same set of owner document IDs as before submission. All four Room rows and the original journal were intact. The relay counted zero broadcasts forwarded in this run. The queue remains pending if the document never appears.

An initial accepted run exposed a second failure. The first read after reconnect returned `NetworkError: no available addresses to use` while the SDK still excluded the disconnected peer. WorkManager marked the request failed. The wallet now retries the journal lookup on retryable SDK read errors and after a successful lookup that finds no matching ciphertext. Only a positive match acknowledges the journaled rows.

**Platform change for automatic retry.** The earlier proposal to supply entropy like Swift does cannot prevent duplicates on current testnet. Through protocol 13, the contract, owner, type and entropy determine the document ID. From protocol 14, the identity-contract nonce also contributes. The int05 testnet probe confirmed this on protocol 15. Two independent puts with the same entropy and encrypted properties both committed. A fresh process found 13 owner documents, up from 11, including two distinct IDs with identical ciphertext. Automatic recovery across the upgrade requires persisting the original signed transition before dispatch, or an equivalent replay-safe operation. Keep reconciling existing hash-only journals by positive confirmation. Track the SDK request, protocol tests and wallet acceptance criteria in the QA item. [Shared recovery requirements](https://github.com/HashEngineering/dash-wallet-qa/blob/499f8db04c86126853e5c874659753588170cc8f/docs/missing-kotlin-sdk/document-create-replay/dash-wallet.md) · [Versioned ID derivation](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/rs-dpp/src/document/generate_document_id.rs#L28) · [Kotlin create](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/documents/DocumentTransactions.kt#L121) · [Native create](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/rs-platform-wallet/src/wallet/identity/network/document.rs#L260) · [Native put](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/rs-sdk-ffi/src/document/put.rs#L186) · [Swift caller](https://github.com/dashpay/platform/blob/f5fd7cee8fa01a94e24e45b8a0067d19b1598e37/packages/swift-sdk/Sources/SwiftDashSDK/FFI/StateTransitionExtensions.swift#L586)

To reproduce, build the testnet debug wallet and focused instrumentation APKs with `-PtxMetadataBroadcastTest`, then install both on a disposable funded testnet emulator with automatic publishing off and an empty queue. This opt-in build routes SDK DAPI calls through localhost port 18443. The driver requires Node.js, Python 3 and adb. Run the accepted case first because the missing case retains its pending changes.

```sh
python3 scripts/test-tx-metadata-broadcast.py --serial "$serial" --owner "$owner" --upstream "$testnet_https_dapi" --cut accepted
python3 scripts/test-tx-metadata-broadcast.py --serial "$serial" --owner "$owner" --upstream "$testnet_https_dapi" --cut missing
```

## Pending publish confirmation, 2026-12-16

Transaction metadata settings and Network Monitor show an outstanding upload independently of restore progress, blockchain sync and the last successful save. The Settings list and the save-before-reset dialog also surface the pending state. The [status observer](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataPublishJournal.kt) uses the active identity’s existing journal, including entries written before this change. Opening a screen performs no network requests and enqueues no work.

| Visible status | Evidence |
| --- | --- |
| Metadata upload awaiting confirmation | The current identity has an unconfirmed upload. This wording stays the same whether a retry is queued or the wallet is waiting for the next scheduled check. |
| Checking upload confirmation… | The publisher is looking for the journaled ciphertext in the owner’s history. This transient state ends when the lookup returns or throws. |

The [worker](../wallet/src/de/schildbach/wallet/service/platform/work/PublishTransactionMetadataWorker.kt) now uses the same singleton sync service and publish lock as periodic sync and the UI. A retry without a journal, including a known pre-broadcast failure, does not display a pending confirmation. A missing match leaves the queue intact. Automatic resubmission of an unresolved `MAYBE_SENT` still requires replay-safe Platform support.

The [restart test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataPublishStatusTest.kt) used a synthetic owner, an isolated on-disk Room queue, the wallet’s DataStore journal and a test worker returning `Result.retry()`. It used controlled history results and rendered the production Compose settings screen with the status observer. No document was broadcast. Android accessibility checked the title and explanation across two app processes, with the same WorkManager request, one attempt and one row. A negative check returned to the queued state. Cancelling the test worker left the upload pending. Run 71 subsequently unified the wording for both states. A positive match removed the row and the label. All 132 focused JVM tests and four Android tests passed.

To repeat the force-stop check with the focused instrumentation APK on a disposable emulator, run both phases inside the test worker’s ten-minute backoff.

```sh
RUN=$(uuidgen)
for PHASE in queue resume; do
  adb -s "$SERIAL" shell am force-stop hashengineering.darkcoin.wallet_test
  adb -s "$SERIAL" shell am instrument -w \
    -e class de.schildbach.wallet.service.platform.TxMetadataPublishStatusTest \
    -e publishRun "$RUN" -e publishPhase "$PHASE" \
    hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
done
```

## Diagnostic privacy, 2026-12-16

The [Android privacy test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataDiagnosticsAndroidTest.kt) uses synthetic metadata, the production publisher’s encoder and document properties, an isolated Room database and the production importer. It checks that the saved memo, card number and PIN remain usable. No document is submitted and no gift card is purchased.

- The only create properties were `keyIndex`, `encryptionKeyIndex` and `encryptedMetadata`. The journal retained the ciphertext hash and queue references. The diagnostic test also supplied a malformed rate, an invalid icon URL, a base64-encoded plaintext probe result and a nested exception containing the payload.
- The test captured formatted Logback output including exception traces at debug level for the provider. An independent scan of 680 logcat lines and 507 wallet log lines found no synthetic private values. Five expected messages in each confirmed that the merge, restore summary, rate error, probe success and probe failure ran.
- The generated support report and its six attachments passed the fixture scan. No debug metadata table was attached. Wallet logs now use `files/log/v2/`. FileProvider rejected the previous wallet log path. This change leaves older local files untouched and cannot recall previously shared reports.
- [JVM tests](../wallet/test/de/schildbach/wallet/service/platform/TxMetadataDiagnosticsTest.kt) check row and card formatting, persisted worker failure messages and the DashSpend support email body. Gift card HTTP clients no longer log URLs and response bodies. Transaction icon requests bypass HTTP logging.
- The focused wallet and Explore Dash JVM suites passed 234 tests. Five Android tests passed, including unreadable document recovery, the 101-document timestamp tie and pending publication status.

To repeat the report check locally, use the focused APKs on a disposable testnet installation. Report generation can collect saved crash traces. This invocation creates the report locally without sending it.

```sh
adb -s "$SERIAL" shell am instrument -w -e checkSupportReport true \
  -e class de.schildbach.wallet.service.platform.TxMetadataDiagnosticsAndroidTest \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

## Wallet-owned metadata codec, 2026-12-16

The [codec module](../wallet/txmetadata-codec) builds without either Platform SDK. It owns the 19-field item model, the read-only CBOR mapping, the [protobuf schema](../wallet/txmetadata-codec/src/main/proto/tx_metadata.proto), batching and the AES envelope. Int05 still handles Platform queries, key derivation and document creation. Only the Android compatibility tests use the legacy txMetadata models and codec.

- Run `./gradlew :wallet:txmetadata-codec:test` for independent wire samples, optional field presence, unknown protobuf fields, malformed batches, IV renewal and document size limits.
- The [Android comparison](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt) restored 50 version 0 and 51 version 1 legacy-encrypted documents with the same timestamp. The two three-item documents straddled the page boundary. All 105 items matched the legacy reader [field by field](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataCompatibility.kt), including transaction ID bytes, timestamp, Unicode, map entries, omitted fields and explicit defaults.
- The legacy wallet also decrypted a three-item version 1 batch encrypted by the new writer. Version 0 coverage uses controlled fixtures. The wallet continues to publish only version 1.
- The new codec passed both version 1 testnet readbacks without publishing again. Both readers agreed on the [int05 upload](#production-publisher-and-legacy-testnet-readback-2026-12-15). The [fresh seed restore](#legacy-testnet-write-and-fresh-int05-seed-restore-2026-12-16) matched all 19 fields of the legacy upload and imported 14 documents with zero skips. The Room checks cover the fields Android persists. The codec preserves `otherData` in memory, but the Room schema has no column for that map.

## SDK identity and key selection, 2026-12-17

Restore and publish take the registered Base58 owner from wallet preferences. The [identity resolver](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataIdentity.kt) matches that owner to exactly one managed, non-watched identity in the bound int05 wallet. It uses the SDK registration index and rejects an invalid slot. Even an empty search must pass this check. Journal keys and restore checkpoints still use the same owner string.

- Restore runs alongside contact sync even if the legacy contact identity is unavailable. A failed sweep stays due. Decryption uses the two indices recorded in each document, regardless of the owner’s current public keys.
- The [publisher](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataPublisher.kt) checks the registration index against the SDK key snapshot. It selects the lowest enabled encryption key ID at medium security, falling back to high-security authentication. This ID selects the encryption derivation path. Int05 `DocumentTransactions.create` and the SDK wallet signer select the signing key.
- The [Android test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGenericCreateTest.kt) publishes, restores and checks the ciphertext hash before consulting the legacy reader. It compares the identity index, key selection, ciphertext and decoded fields with the legacy wallet.

On testnet the registered owner had 14 documents before the run. Both wallets agreed on identity index 0 and encryption root 4. The SDK rejected an unrelated owner, then published one synthetic document at revision 1. After starting with an empty SDK store, the same seed rediscovered the identity and restored 15 documents with no skips. The legacy-published fixture matched all 19 fields. A separate process read the new document again, verified its ciphertext hash and found the synthetic transaction exactly once.

Repeat the read without spending testnet credits on a debug wallet bound to the same owner.

```sh
adb -s "$SERIAL" shell am instrument -w \
  -e class de.schildbach.wallet.service.platform.TxMetadataGenericCreateTest \
  -e txMetadataRun 107a5370-200d-49ae-88ed-6cee3a405554 \
  -e txMetadataDocumentId E7nfPtJyR1KcWiYeVfj2dwLC47z8RFfvKuR5maQEtoCw \
  hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
```

The focused JVM run passed 384 tests, including [owner and key selection](../wallet/test/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataIdentityTest.kt), [restore without a legacy contact identity](../wallet/test/de/schildbach/wallet/service/platform/PlatformSyncIntegrityPassTest.kt), binder, pagination, codec and journal checks. The Android suite also passed the 101-document timestamp tie, publish status and diagnostic privacy checks.

## Run 71 memo clear and reset, 2026-12-18

[D-71S5-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-01.md)
and [D-71S5-02](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-02.md)
share a cause. Restore stored an explicit empty memo but treated it as an omitted field when
updating the visible transaction. A later Past save could then publish the stale display value.

The wallet now preserves the difference between an omitted memo and a clear. A one-time Room
repair clears previously imported stale text only when it matches a prior Platform value, the
latest memo is empty and no memo edit is queued. The Past scan will not infer a new note over a
clear. An explicit new local edit still goes through the change queue. The wallet cannot distinguish
an old note **already republished** by an affected build from an intentional new edit. Clear that
note again on a fixed build.

### Testnet regression

Use [TxMetadataMemoClearTest](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataMemoClearTest.kt)
on two disposable testnet wallets with the same funded owner, an empty queue and automatic publishing
disabled. Pass the same `memoOwner` and fresh `memoRun` UUID throughout. Set `memoPhase` for each invocation.

| Device and phase | Required result |
| --- | --- |
| A `seed`, B `receive` | One note is published and visible on both devices. |
| A `clear`, B and A `verify` | Both see exactly the original and the clear, with a blank visible row and an empty queue. |
| B `save` | A stale display value passed through the Past comparison queues no memo. The real Save data and reset wallet dialog publishes a separate service edit. The third document omits the memo. |
| A `replay`, clean B `fresh` | The service edit is present and the memo remains blank. The fresh check requires no pre-existing transaction or document rows for the fixture. |

The test uses a synthetic transaction and excludes unrelated wallet history. The committed test
stops at the dialog's successful handoff so a routine run cannot wipe a wallet. For the December 18
int05 run, a temporary device-only check called the production wipe on the disposable reader after
the save and verified wallet removal and completion of the wipe marker. The writer then read back
exactly three fixture documents. A clean emulator copy bound the same seed to an empty int05 SDK
store, rediscovered the identity and restored all 18 owner documents with zero skipped in an
isolated database. Replaying the three fixture documents into empty wallet rows preserved the
service edit and the empty memo, including the transaction list projection. The original run 71
build used int06. This check covered the sync and reset paths on the branch's int05 pin.

Testnet run UUID `4c606324-ccd5-43a9-9696-96ade3087a72`. The focused checks passed with 381 wallet
JVM tests, five codec tests and six Android regression tests in addition to the live checks.

## Run 71 retries and filtered edits, 2026-12-18

[D-71S6-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S6-01.md)
affected a create that failed before signing. The wallet reads owner history first, then
`DocumentTransactions.create` reads the contract again. Both can exhaust the available addresses.

- A retryable SDK error while reading history precedes all creates in that call. Keep the queue and retry.
- For the native create, require code 99 and the outer `Failed to fetch contract <wallet-utils ID> for document create`
  stage on the pinned int05 build or [run 71's int06 build](https://github.com/dashpay/platform/blob/7d2a3e482d/packages/rs-platform-wallet/src/wallet/identity/network/document.rs#L196-L203).
  The inner transport wording can change. Release the unsent journal and preserve every queued row.
- A timeout, address exhaustion alone or a failed put is insufficient proof. Keep an ambiguous journal
  until its ciphertext is found. Previously held journals have no failure-stage evidence.

[D-71S5-03](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-03.md)
affected scheduled Future saves. Only enabled fields count toward the publish frequency or enter the
batch. The journal records the enabled field groups with the existing row IDs and timestamps. A confirmed
batch removes only those fields, even if the settings changed or the app restarted. The remaining fields
stay on their original rows. An explicit Past save still selects all groups. Already deleted queue entries
cannot be reconstructed from a receipt.

### Testnet evidence

The branch used int05. The run 71 int06 contract-read wrapper was checked against its Platform
source and covered in JVM tests without changing the wallet's SDK pin.

- Native contract timeout, run `03a43107-16ec-4b34-9981-eafdf82de509`. The relay saw no broadcast
  before reconnection. The SDK reported `NoAvailableAddressesToRetry`, code 99 and `MAYBE_SENT`.
  WorkManager retained the four original rows and cleared the unsent journal. The next attempt
  reached Platform, then timed out waiting for confirmation of batch one. The wallet retained the
  journal for that genuinely ambiguous result. On retry it found the first ciphertext and sent only
  batch two. The relay forwarded two successful broadcasts total. A new process verified one copy
  each of `3KEuhVmofoDZvLdSTCQVYtoRhH9CynBS1EGCeqebhJXc` and
  `5H3yNbip8oaqFwfUmLiGcWCeYD7aENeeuytCXBYHLzJK` with exact protobuf matches and an empty queue
  and journal.
- Owner-history timeout, run `4069bb9d-c515-4fe5-ae96-4b426d53cab5`. The first attempt retained all
  four edits with no journal and no broadcast. After reconnect the same WorkManager request succeeded.
  The relay counted two successful broadcasts. A second process found exactly one copy of each batch,
  verified both decrypted payloads and checked the queue and journal were empty.
- Future filters, run `b73ced53-1275-4aa2-bafc-7ac94ff04be6`. Three independent app processes
  verified that only the service was published first. The memo and both tax edits survived
  restart. Another filtered save kept the row IDs unchanged and sent nothing. Re-enabling the fields
  published the three held edits in one document, without the service. A final empty-queue save
  sent nothing. The full owner history contained exactly two documents for these transactions.

The focused suite passed 385 wallet JVM tests, five codec tests and six Android regression tests.
The JVM tests covered all 32 filter combinations, explicit clears, repeated acknowledgement, pending
receipts from older builds and an edit made while confirmation was pending.

### Reproduction

Use a disposable funded testnet wallet with automatic publishing off and no pending changes. Build the
relay APKs as in [the broadcast test](#disconnect-during-the-signed-broadcast-2026-12-15). Run the
driver twice, once with `--cut history` and once with `--cut preflight`. The first interrupts the initial
read. The second waits for the owner document query, then interrupts the native contract read. Both
reject a premature broadcast and verify the two decrypted batches from a second process.

For [the filter test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataFilterTest.kt),
install the ordinary testnet debug APKs. Use one `filterOwner` and a fresh `filterRun` UUID. Invoke
`filterPhase` in order as `filter`, `release` and `verify` in separate processes. The test invokes the
same Future publisher directly to avoid waiting for the timer. It checks a standalone memo, a mixed
service and tax row, and a second transaction with only a filtered tax edit.

## Run 71 Future scope and publish failures, 2026-12-18

[D-71S5-04](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-04.md)
affected the scope of automatic saves. Enabling Future records a new start time in the same
DataStore write as the switch. Filter and frequency changes preserve it. Turning Future off and
on starts a new window. If an older build left Future on without a valid timestamp, the wallet
starts the window at recovery time.

The frequency check and the publisher now use the same Room query. Both the transaction and the
queued edit must be strictly newer than the current activation time. The transaction must also
have passed the usual randomized waiting period. Older edits stay on the device until the user
explicitly saves Past or saves before reset.

[D-71S5-05](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-05.md)
affected the status shown after a publish failed. Settings and Transaction metadata now follow
the latest save request, including work enqueued after leaving the screen. Failed saves show an
error and instructions to retry. Scheduled failures and queued retries show an automatic retry
notice. A pending confirmation takes priority so the wallet never suggests resubmitting an
uncertain create. Save data and reset wallet keeps the dialog open on failure.

### Testnet verification

Run `b6b301a5-15b0-4d58-bbae-6ec6dab5fcb2` used the branch's Kotlin SDK 5.2.0-int05 on a disposable
testnet wallet. Run 71 used int06. The test used synthetic transaction IDs and real encrypted
Platform documents. It advanced the scheduler clock seven minutes to pass the debug holdback.

- With networking disabled, the scheduler selected one of four transactions. Both screens
  showed the retry warning. All four edits remained queued and no create was pending.
- After reconnect, the first pass published the one new transaction. The second pass found no
  eligible work. Decrypted owner history contained its memo once. An edit queued while off, a
  later edit to an old transaction and a transaction from the prior opt-in stayed local.
- A 5,000-character test memo forced the real Past worker to fail before broadcast. Both screens
  showed the failure again after process restart. The previous save marker and all pending edits
  survived. Correcting the memo and retrying produced one document with the three older
  transactions. A new process verified exactly two matching documents, all four expected memos,
  an empty queue and no pending create.
- The field-filter regression also passed across three processes in run
  `4d9864b9-703b-4bf3-96ac-393203522934`.

The final debug APK verified both histories again. The focused regression suite passed 387
wallet JVM tests, five codec tests and six Android tests.

### Reproduction

Use [TxMetadataFuturePublishTest](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataFuturePublishTest.kt)
on a disposable funded testnet wallet with Future off, no queued changes and no pending create.
The test changes the Past save marker to exclude unrelated history. Use a fresh `futureRun` UUID
and the same `futureOwner` in four consecutive instrumentation processes. Set `futurePhase` to
`future`, `fail`, `retry` and `verify`, in that order. For the first phase, pass
`-e futureOffline true`, disable connectivity when `TxFutureTest` logs `Ready to disconnect`
and restore it at `Ready to reconnect`. Each transition has a 60-second timeout.

## Run 71 missing rates and pending confirmation, 2026-12-18

Merged Phase 2 through `5326043cb`. The provider uses the SDK address lookup and updates only
supplied columns. A concurrent correction of the transaction value and direction survives a
metadata update. An omitted memo preserves the local text and an explicit empty memo clears it.
Historical repairs continue to protect newer local edits.

[D-71S1-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S1-01.md)
came from converting a missing exchange rate to the string `"null"` while merging stored
documents. The merge now leaves that field absent. A separate one-time update replaces just
that literal in the rate column with SQL `NULL`, including on installs that completed the old
merge. It leaves real rates, timestamps, memos and queued changes alone.

[D-71S6-02](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S6-02.md)
made the message depend on whether WorkManager had a retry enqueued. Both waiting states now
show **Metadata upload awaiting confirmation** and the same explanation. Only an active lookup
shows **Checking upload confirmation…**. An ordinary failure with no pending journal retains its
own error or automatic retry message.

### Testnet verification

A disposable wallet using Kotlin SDK 5.2.0-int05 restored 28 testnet documents with zero skips
after a fresh seed bind. The [Run 71 test](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataRun71Test.kt)
used two existing encrypted documents. It made no new creates.

- The stored-document merge produced SQL `NULL` for a memo-only transaction and preserved the
  legacy document's USD rate. Injecting the old text value after a completed merge exercised
  the upgrade repair. A repeat pass and an app restart preserved the corrected value.
- The test recorded the real memo document's ciphertext hash to simulate a lost response. It
  used a test worker to queue a retry, restarted the app and cancelled that worker while keeping
  the journal. Accessibility checks found the same title in Settings and Transaction metadata
  and the same detail on the latter screen across both processes. A positive lookup in the
  owner's testnet history cleared the journal and the visible message.

Use a disposable testnet wallet with Future disabled, an empty queue, no pending journal and
neither fixture in its local metadata table. Pass `run71Owner`, `futureRun` and `legacyDocument`
to each process. Use `run71Phase` values `rates`, `queue` and `resume` in order. This run used
Future fixture `b6b301a5-15b0-4d58-bbae-6ec6dab5fcb2` and legacy document
`8HGEhourcqUXEtPskpWKFtZtVbXvzV1wPh7vH8XjHoaG`.

The focused suite passed 423 wallet JVM tests, five codec tests and six Android regression
tests, including the local support-report privacy check. The memo-clear and Future testnet
histories also passed readback after the merge.

## TM-09 and TM-10 edit fixtures, 2026-12-18

### TM-09 — conflicting edits across pages

[TxMetadataTiedRestoreTest](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt)
supplies controlled encrypted pages to the wallet's pager and decryptor. All 102 documents
share an update timestamp. The first page ends with document 100 (CBOR, first memo). The
exclusive cursor returns document 101 (protobuf, second memo), then 102 (CBOR, service only).
All three refer to one transaction. The test checks the legacy decryptions and the exact
document order used by the Android wallet. This tests the supplied order, without assuming a
particular order for arbitrary live timestamp ties.

| Restore path | Visible memo | Service | Queued edits |
| --- | --- | --- | --- |
| Clean | Second memo | Preserved | 0 |
| Interrupt during 101 and reopen Room | Second memo | Preserved | 0 |
| Clean with a newer local edit | Local memo | Preserved | 1 |
| Interrupt during 101 with a newer local edit | Local memo | Preserved | 1 |

The interrupted import rolls back document 101, leaves 100 committed and applies only the
remaining two on retry. A repeat sweep applies zero. Two local re-merges preserve the results
and the original queued row ID and timestamp. The remote history retains all three supplied
edits exactly once. Each case uses its own temporary Room database.

### TM-10 — edit while publishing

[TxMetadataPublishEditTest](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataPublishEditTest.kt)
uses a disposable, funded testnet wallet with Future off, an empty queue and no pending
confirmation. The first two phases spend testnet credits. Use a fresh UUID for each new run.

1. `edit` queues two synthetic memos large enough for separate documents. The first confirmed
   create pauses before local acknowledgment. A second coroutine edits the first transaction.
   The receipt must still reference the original row version. At the next confirmation only the
   second original row and the later edit may remain. After both confirmations only the later
   edit may remain.
2. `publish` starts a new process and checks the retained row's ID, timestamp, value and the
   two original documents before submitting the edit. The new receipt must name that exact row.
   A subsequent empty save must do nothing.
3. `verify` starts another process. It checks the three confirmed document IDs and exact
   decrypted protobuf values, then imports them twice into an empty reader. The first pass
   applies three documents and the second applies zero. The first transaction displays the
   newer memo and the second retains its original memo. The queue and journal are empty.

Testnet run `737723e6-0456-4a59-9014-8309b4ad1494` passed on 5.2.0-int05. The first attempt
to publish the later edit stalled in the SDK's owner-history read before submission. After
checking the call stack and absence of a create journal, we stopped that process and reran
`publish`. The same queued edit and both original documents were present. Testnet returned
exactly one copy of each of the three matching documents.

| Batch | Testnet document |
| --- | --- |
| Original first memo | `FoffsjESyoaQ4GuDtXnyRoBXAD4LajEqdaXeg3oMWpgV` |
| Original second memo | `466F2qYNcYstY2G6BnhDBXf8vmZFYHk77tA2p2jaPJaN` |
| Later edit | `GdZrVMSoffZR1qeUduEk8gTSvn9gWQBMKZHA7m9f5beB` |

### Running the fixtures

Install the testnet debug app and instrumentation APKs. Set `ANDROID_SERIAL` to the disposable
device. TM-09 runs independently. For TM-10 set `OWNER` to the bound testnet identity. Keep
the same device, owner and UUID across all three processes. Stop on a failure and inspect the
queue and journal before retrying. An absent document alone cannot prove a create was unsent.

```sh
runner=hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
pkg=de.schildbach.wallet.service.platform
adb shell am instrument -w -e class "$pkg.sdk.TxMetadataTiedRestoreTest#conflictingEditsAcrossPagesSurviveRetryAndLocalRemerge" "$runner"

run=$(uuidgen)
echo "$run"
for phase in edit publish verify; do
  result=$(adb shell am instrument -w -e class "$pkg.TxMetadataPublishEditTest" \
    -e editOwner "${OWNER:?Set the testnet identity}" -e editRun "$run" -e editPhase "$phase" "$runner") || break
  printf '%s\n' "$result"
  printf '%s\n' "$result" | grep -Fq 'OK (1 test)' || break
done
```

## TM-11c and TM-11d reset and wallet isolation, 2026-12-18

Use an independent, disposable testnet emulator named `MetadataReset`. The driver **erases the
wallet** and spends testnet identity credits. Verify the source backup first. Install both
debug APKs, bind the registered SDK identity and turn off automatic publishing. Start with
at least one published memo, no outstanding work or unsaved changes and no other writer.
Keep the emulator connected and put the JDK debugger on PATH or set `JDB`.

```sh
python3 scripts/test-tx-metadata-reset.py --serial "${ANDROID_SERIAL:?Set the disposable emulator}" \
  --owner "${OWNER:?Set the registered testnet identity}" --wipe-disposable
```

The fixture queues two synthetic edits that require separate documents. It pauses the
WorkManager job on the first Room acknowledgement, verifies the exact row version and
ciphertext on Platform, then calls Reset Wallet without saving. A second debugger breakpoint
watches for any SDK create after the reset marker is durable. The test resumes the worker
and checks cancellation, wipe completion and the original owner's document IDs on cold start.
The unsent second edit is intentionally discarded. This is separate from Save data and reset.

The same app installation restores a fresh, unfunded testnet seed through the seed restore
view model and binds it to the SDK. No recovery words leave the device. The driver compares
wallet fingerprints across a further process restart. It checks that the old identity cannot
be used for either SDK metadata operation and that the original document set grew by exactly
the first batch. A failed run must be investigated before starting another publish. Keep
the same installation and use read-only verification for an uncertain submission.

### Testnet observations

- **TM-11c passed** on a fresh Pixel 9 clone. Run `2454a7ec-61fb-458e-80f4-206bbfe4a5a8`
  passed all four instrumentation phases without a recovery launch. Of two planned batches,
  exactly one was submitted and confirmed. The worker was cancelled, the wipe completed in
  the same process and no second SDK create occurred after the reset marker was written.
  All three later testnet reads matched the baseline plus one document.
- During an earlier run the SDK returned `MAYBE_SENT`. WorkManager found the first
  ciphertext on retry. The process stopped with the wipe marker already durable. Startup
  resumed the wipe. On the next cold start there was no wallet and just one additional
  document on Platform.
- In a separate run the first batch was confirmed while both edits belonged to the worker.
  WorkManager cancelled it and the debugger saw no second create after resuming it.
  WebView failed to resolve a changed Google Play Services APK during cookie cleanup.
  The marker stayed pending and wallet replacement was refused. A normal relaunch
  finished clearing the databases and SDK secrets. The empty, restore and restart checks
  then passed on the same installation.
- **TM-11d passed for a fresh wallet** — The replacement SDK wallet had a different fingerprint which survived
  restart. Both times the metadata tables and queue were empty. There was no prior
  checkpoint, unreadable-document retry, submission journal, pending banner, error flag,
  active publish work or save timestamp. Publishing and all five field filters were off
  and the frequency was back to its default. Read and publish both rejected the old
  identity before submission.
- The fresh seed had no registered DashPay identity. This covers isolation for a new wallet.
  Restoring a second registered owner's own encrypted history remains untested.

## TM-06, TM-08 and TM-12 synthetic gift cards, 2026-12-19

[TxMetadataGiftCardTest](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataGiftCardTest.kt)
passed on a disposable Pixel 9 emulator with the testnet debug build and Kotlin SDK 5.2.0-int05.
The test used synthetic transactions and encrypted documents. It made no gift card purchase
and sent no support report.

### TM-06 privacy filters

The fixture used Future with After every transaction. Both new transactions started with
all five field groups. The test advanced only the scheduler clock by seven minutes to pass
the testnet holdback. It decrypted the matching testnet documents after each pass and
compared complete protobuf messages, including field presence.

| Pass | Enabled | Confirmed contents | Still queued |
| --- | --- | --- | --- |
| 1 | Payment and tax categories | A categories only | A memo, fiat and gift card |
| 2 | Private memos, fiat prices and gift card data | A and B details only | B categories |
| 3 | Payment and tax categories | B categories only | None |
| 4 | Same as pass 3 | No additional document | None |

The disabled fields were absent even with another field enabled on the same transaction.
Re-enabling each group published its held edits exactly once. The all-off Future configuration
failed validation. The JVM projection test covered all 32 combinations.

An earlier attempt gave B a wire timestamp older than the Future opt-in. Importing the fiat
fields applied that timestamp, making B ineligible on the next pass. A read-only check found
both category edits still queued. The clean run used the same transaction time locally and on
the wire. It used a separate clone and fresh transaction IDs.

### TM-08 field parity

- A fourth live document used the SDK publisher directly for a full item with `otherData`
  and a sparse item with explicit zero and empty values. Room has no `otherData` column.
- After a process restart the legacy client independently fetched all four documents by ID.
  The encrypted bytes matched. Both readers agreed on all 19 fields and optional presence
  for six items, including leading zeros, Unicode, icon and merchant URLs, barcode and format,
  order, index, challenge and map entries.
- The reverse direction passed using the [legacy-published testnet document](#legacy-testnet-write-and-fresh-int05-seed-restore-2026-12-16)
  with a fresh SDK store. The controlled mixed CBOR/protobuf 101-document restore and legacy
  decryption of the wallet-encoded batch also passed. Live coverage was version 1 protobuf.
  No archived version 0 CBOR document with known plaintext was available for this run.

### TM-12 diagnostic privacy

An oversized memo forced a real WorkManager save to fail before broadcast. The edit stayed
queued, the journal was empty and there was no matching document. Correcting the memo
allowed the filter passes above. The test scanned for synthetic markers in text, hexadecimal
and Base64, including markers embedded in larger payloads.

| Surface | Result |
| --- | --- |
| Failed worker output, checked again after restart | 0 matches |
| Wallet log, five SDK log files and eight DataStore files per scan | 0 matches |
| Failure, success and restart support reports, six attachments each including logcat | 0 matches |
| Independent app logcat and WorkManager database and write-ahead log scan | 0 matches |

### Repeating the test

Use a disposable testnet emulator with a funded, bound identity, an empty queue, no pending
confirmation and Future off. Install the debug and instrumentation APKs. The publish phase
spends testnet identity credits. Use the same installation and UUID for the read-only check.
Stop on failure and inspect the queue and journal before any new submission.

```sh
run=$(uuidgen)
runner=hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
testClass=de.schildbach.wallet.service.platform.TxMetadataGiftCardTest
for phase in publish verify; do
  result=$(adb -s "${ANDROID_SERIAL:?Set the disposable emulator}" shell am instrument -w \
    -e class "$testClass" -e giftPhase "$phase" -e giftRun "$run" \
    -e giftOwner "${OWNER:?Set the registered testnet identity}" "$runner") || break
  printf '%s\n' "$result"
  printf '%s\n' "$result" | grep -Fq 'OK (1 test)' || break
done
```

## TM-07 weekly scheduling, 2026-12-19

**Passed on testnet.** On wallet commit `1e3cb103f`, the real timer published one
document for two transactions. All three original changes were present exactly once.
The next tick and a process restart preserved the same document and held a new edit.

The run used a disposable Pixel 9 clone, testnet debug 12.1.1 (12010100) and
`5.2.0-int05-20261214.014846-1`. The wallet APK SHA-256 was
`45ccf327f6f19fabfb06790c094931864bb2c218362ad6e8fcf7a4437a78ad19`.
The original test identity had 82,126,610 credits. After one 0.01 tDASH top-up,
the Buy Credits worker and an independent Platform read both reported 1,074,026,670
credits. There was no pending top-up. The runs below used fresh synthetic transaction
IDs and left the earlier pending submissions alone.

| Scenario | Observed result |
| --- | --- |
| Six days and exactly seven days | Both checks held two memos and one tax edit for two eligible transactions. No matching document appeared. |
| Eight days since last save | After the initial tick, only the stored last-push time changed. The next three-minute tick started one batch at 09:07:24 PST. It saved both items, cleared three rows and left no pending receipt or failure. |
| Next tick and restart | At 09:10:33 PST the timer saw a new eligible edit and held it. The first restart stalled in the SDK history read. A fresh process completed the check and two simulated next-day passes. The document ID, save time, row ID, row timestamp and memo stayed unchanged. |
| After ten transactions | Ten edits across nine IDs stayed queued. The tenth ID triggered one document with all ten items, including the edit held after the weekly save. |
| After every transaction and off | One new transaction produced one document. Two passes with publishing off left only the local memo edit queued. |

An independent read found 41 owner documents after the weekly save and 43 after the
threshold tests. The complete history decrypted. The three matching documents contained
13 distinct transaction IDs. The legacy wallet fetched each document by ID and matched
the encrypted bytes and decoded fields. No document matched any of the three earlier
failed fixtures. The final identity balance was 949,355,450 credits.

| Setting | Testnet document ID | Items |
| --- | --- | ---: |
| Once a week | `HXufcbmbduiSUu4Kqa7ErNnrwwzmeq1PSybQTUMPKGYu` | 2 |
| After ten transactions | `CrgmCNx7gKrbupHLcdWNUcqkyPzFhHBTPVy1NFdRbpeY` | 10 |
| After every transaction | `6QR4kXeVBAK1HvFZEF9y93tyMnmfrn9SZ3kGdFDRyFqg` | 1 |

### Earlier failure and recovery checks

| Scenario | Evidence |
| --- | --- |
| Insufficient credits | The timer attempted one batch of two items. The SDK returned `MAYBE_SENT` (99). The next tick checked history without another create. |
| Restart after the failed submission | Each of three separate fixtures had zero matching documents, all three rows intact, a pending receipt and the expired last-push time. The diagnostic run reported insufficient identity balance at the document put. No submission was replayed. |
| Restart with a matching document | A staged receipt used the ciphertext of an existing synthetic legacy testnet document. The timer found that document, acknowledged the memo and tax rows and cleared the failure and receipt. Two scheduler checks one day into the new week held a later edit. History still contained exactly one matching document. |

The [Room regression tests](../wallet/test/de/schildbach/wallet/service/platform/TxMetadataWeeklyScheduleTest.kt)
use the production scheduler with a simulated SDK publisher. Before the fix, confirming the
last batch from history left the previous save time expired. A later edit published a day
into the new week. The recovered save now advances the timestamp when confirmation consumes
the last eligible rows. An empty pass or an absent document leaves the timestamp alone.

Both immediate and delayed confirmation passed locally. Three changes became one batch with
two items. The next edit stayed queued across service recreation. With the ten-transaction
setting, ten changes for nine IDs remained queued until the tenth ID arrived. The off and
after-every settings also passed locally. The focused run passed 64 wallet and 5 codec tests,
the testnet debug and focused instrumentation builds, and `ktlintCheck`.

### Repeating the live check

Use [TxMetadataWeeklyTest](../wallet/androidTest/de/schildbach/wallet/service/platform/TxMetadataWeeklyTest.kt)
on an isolated testnet debug emulator. Start with a funded, bound identity, Future off, an
empty queue and no pending receipt. The fresh run spends testnet credits. Use a new UUID
per fixture and keep it across processes. The test changes the saved timestamp and leaves
the device clock alone. Allow time for two three-minute ticks after the initial check.

```sh
run=$(uuidgen)
runner=hashengineering.darkcoin.wallet_test.test/androidx.test.runner.AndroidJUnitRunner
testClass=de.schildbach.wallet.service.platform.TxMetadataWeeklyTest
weekly_phase() {
  adb -s "${ANDROID_SERIAL:?Set the disposable emulator}" shell am instrument -w \
    -e class "$testClass" -e weeklyPhase "$1" -e weeklyRun "$run" \
    -e weeklyOwner "${OWNER:?Set the registered testnet identity}" "$runner"
}
for phase in weekly restart thresholds; do
  result=$(weekly_phase "$phase") || break
  printf '%s\n' "$result"
  printf '%s\n' "$result" | grep -Fq 'OK (1 test)' || break
done
```

If the weekly create is uncertain, stop and use `weekly_phase inspect` with the same UUID.
Keep the pending receipt. For the independent recovery check use a separate clean clone,
a new weekly UUID and the original synthetic legacy fixture's UUID as `-e weeklyLegacyRun`.
Run `stageReceipt` then `recover` in separate processes. This checks an existing document
and cannot establish the success of a fresh weekly create.

## TM-01 through TM-05 on testnet, 2026-12-19

The instrumented checks found no lost or duplicate edits. Three saves added
three documents to the original 49. A separate reader rebuilt all 52 from
testnet and found 71 unique (document ID, transaction ID) pairs. Five pairs
belonged to this run, carrying seven field changes across three transactions.

| Case | Observed result |
| --- | --- |
| TM-01 | With automatic saving off, two distinct notes (one Unicode) and the Transfer In and Transfer Out tax categories survived a force-stop and reopen on legacy A. The four changes remained queued. T3 stayed untouched and all 49 remote IDs stayed unchanged. |
| TM-02 | Legacy Past saved the four changes in one document. B discovered the same owner from a fresh SDK seed binding. With empty metadata tables it fetched and applied 50 documents, skipped zero, matched T1 and T2 by ID and left T3 and the outgoing queue empty. |
| TM-03 | B changed T1’s note and added T3’s note in one int05 save. A decrypted both edits, showed the new values in the transaction data and retained T2 and both tax categories. The 51 documents contained each expected batch once. |
| TM-04 | After restarting B, both refreshes fetched two documents, applied zero and skipped zero. The 51 IDs, 70 unique stored pairs, settings and displayed-note data stayed unchanged. The queue and confirmation journal were empty. |
| TM-05 | Legacy C queued a new T2 memo. After the in-place upgrade the owner, confirmed transaction IDs, settings, memo, queue row ID and timestamp matched before and after a 51-document refresh. Zero applied or skipped. Publishing added only the T2 memo. Restarting C and refreshing the independent reader again each applied zero, with no pending changes. |

**Scope and setup.** The disposable Pixel 9 copies ran Android 16 arm64-v8a
and `hashengineering.darkcoin.wallet_test`. The wallet had two confirmed
transactions. T3 was a synthetic transaction ID. The run exercised the provider,
Past publisher, restore service and transaction-list data with temporary Android
instrumentation. Past was limited to explicitly queued edits to avoid publishing
unrelated history. Manual UI checks with three confirmed transactions and the
full Past history scan remain outside this run.

The separate legacy snapshot initially held 68 pairs and lacked the latest
T1 edit. Before staging the upgrade, a legacy refresh recovered it and a new
process verified 70 pairs and no pending changes. C then used `adb install -r`
without clearing data. Android retained the app ID and first install time.
Only the separate reader B started the final verification with empty Room
tables and a reset restore checkpoint. It applied 52 documents with zero skips,
then refetched three and applied zero.

| Debug build | Wallet revision | SDK | APK SHA-256 |
| --- | --- | --- | --- |
| Legacy 12.1.0 (12010004) | `v12.1.0` (`d0193cb31`) with test accessors | int04, legacy txMetadata | `19deaead84373b5ccf2279daa63183964e24eaff44605049442ceb7f4d92cf77` |
| Candidate 12.1.1 (12010100) | `5079cfc53` | `5.2.0-int05-20261214.014846-1` | `8cafb310f31cf25d09c9b655e6892d8c024efc3e622e4bc6a61414b2baea3479` |

Both builds used debug certificate SHA-256
`67deff2f22cfd63749c2546e1ea61bdf88a8bbba5f7aa5fcb9020e272c401f34`.
The distributed legacy APK had a different signer, so the upgrade used the
legacy source build.

## TM-13 through TM-16 restore rerun, 2026-12-19

All four cases passed on wallet `e1b8a71bb`, testnet debug 12.1.1 (12010100),
on an empty Pixel 9 emulator running Android 16, arm64-v8a. The SDK pin was
`5.2.0-int05-20261214.014846-1`. The tests used controlled page responses or
decoded documents and the production restore code. They required no funded
identity. See the [separate live cursor check](#int05-mainnet-cursor-verification-2026-12-14)
for network pagination.

| Case | Observed result |
| --- | --- |
| [TM-13](#restore-progress-and-page-failures-2026-12-16) | The page-two failure showed 100 fetched, zero applied, no stored rows and no completion marker. Retry used the 100th ID as the exclusive cursor and applied 101 distinct documents in two pages. The next inclusive refresh fetched both pages, applied zero changes and preserved every row and the checkpoint. |
| [TM-14](#atomic-restore-after-process-death-2026-12-16) | The test killed the process after item two of four in document 51. A different process found 50 committed rows and no rows or cards from document 51. Recovery wrote the remaining 54 items. All 104 records, four gift cards and the newer queued memo matched. Repeat import wrote zero. |
| [TM-15](#one-time-history-scan-2026-12-16) | Killing the process during repair left one of four historical items committed. Restart repaired exactly three missing items. The next process used the newer checkpoint and wrote zero. The queued clear, local memo, merchant and newer service survived. A different owner still started at zero. |
| [TM-16](#unreadable-document-recovery-2026-12-16) | Across four processes, ID lookups were 0 → 2 → 2 → 1, pending IDs were 2 → 2 → 1 → 1 and stored rows were 1 → 2 → 3 → 3. One failed lookup recovered on the next pass. Only the first scan started at zero. The permanently malformed document kept the result incomplete. |

The [TM-13 fixture](../wallet/androidTest/de/schildbach/wallet/service/platform/sdk/TxMetadataTiedRestoreTest.kt)
now asserts why 105 decoded items produce 103 stored pairs. Each of the two
documents at the page boundary includes one transaction ID without any metadata.
The extended test passed on the same wallet APK, including the repeat refresh.
All 16 focused JVM tests for paging, document boundaries and restore passed.
The debug builds and `ktlintCheck` succeeded.

## TM-17 through TM-20 on testnet, 2026-12-19

Tested wallet `73056d1fa` on disposable arm64-v8a Pixel 9 clones with testnet debug
12.1.1 (12010100), package `hashengineering.darkcoin.wallet_test`, and SDK
`5.2.0-int05-20261214.014846-1`. Each case started with four synthetic changes
for two transactions. The 2,200-character memos forced separate batches.
TM-17 and TM-18 used the normal testnet debug build. TM-19 and TM-20 used the
opt-in broadcast relay. Only the test harness and documentation changed in this rerun.

| Case | Interruption and outcome | Original WorkManager request |
| --- | --- | --- |
| TM-17 | Killed after create returned, before Room acknowledged the first batch. The stopped checkpoint contained four rows and a receipt for rows 1 and 2. On restart the first ciphertext matched and the worker published only batch two. | `747b185f-0fb9-48db-a44b-0f635067f16f` |
| TM-18 | Disconnected at SDK create entry. The contract read failed before broadcast. All four rows survived offline, the unsent receipt cleared and its ciphertext never appeared in history. The same request retried after reconnect. | `c63e9f46-c609-4546-923c-8cc1a3576d15` |
| TM-19 | Forwarded the signed request, dropped the response and stopped the wallet with four rows and the first receipt. The resumed worker matched batch one and submitted just batch two. Both RPCs returned HTTP 200 and gRPC 0 upstream. A further interruption left batch two uncertain until a history lookup confirmed it without a third broadcast. | `be37ecf3-5a5d-4baa-9cfa-104b5caf76b1` |
| TM-20 | Dropped the signed request before forwarding it. The worker completed a lookup with no match. All four rows, the journal and the past-save cutoff survived restarts. The status remained `RETRY_QUEUED` and the relay saw zero forwarded requests. | `db30434e-2f2f-493c-9e05-651cb5a8b2e3` |

TM-17 through TM-19 each finished with `SUCCEEDED`, an empty queue and no journal.
For each fixture the owner gained exactly two document IDs. Both decrypted protobufs
matched the transaction IDs, timestamps, memos and services. A separate read using
the normal SDK connection found all six transactions once each across 49 documents,
up from 43 before these runs.

| Case | Batch one | Batch two |
| --- | --- | --- |
| TM-17 | `EDZpCWiZ82Y54emMzMZNtwNUR5Lr9DWb3Xw3abvw5LX4` | `8awUeDjFVZgkMEHYf41Fk5WfKuUryzTeR1qrvHNiwk2n` |
| TM-18 | `4d4XtBQuKiwX5DeEdQDXLzZHxz1GwS2hSf4SNaxBhjJe` | `J9Hj4rXXT7hbUjBccUQedJwuMCYg1txCjxn77KEcRw3T` |
| TM-19 | `3MSb1pzQ3hb63puF7DGTqeFC71AHwnvTAFqEtcBuoxto` | `4xCYdbmPnbqhFUzZZDYmmkK2SDT3hhXgvxFZCi6z5F8T` |

### Builds and reproduction

| Cases | Wallet APK SHA-256 | Instrumentation APK SHA-256 |
| --- | --- | --- |
| TM-17 and TM-18 | `4f3774ca7903a1ff4247bf018b2209ff5cbaa7a9c36abdd24f75c79b363a992f` | `cb0c5c999013d069769e5565a1086aaf7e875c200b0ce55e8ba274e3e2bd0037` |
| TM-19 | `a4ccf3f05ed925b0125c3f6236ba22548011693e21599837280cbea47279de81` | `934c282270c792d1f1a4118eadfd367b6b8cefef7a2a476131479fbf26c6501f` |
| TM-20, first run | Same relay wallet APK as TM-19 | `52a93f049d94b0d422b9555d4260af088e80761a0d14828231e1e508152d1c84` |
| TM-20, repeat | Same relay wallet APK as TM-19 | `de0c5acefc62d433ea02430f69e128cc0ef5d6db730d3f91ac03413c41324ca3` |

Use the [queue runner](../scripts/test-tx-metadata-queue.py) and
[broadcast runner](../scripts/test-tx-metadata-broadcast.py) as described above.
Run the missing case last on a separate clone. Keep the pending journal intact.

* TM-17 required reattaching the debugger while the gate was closed. Room had
  switched threads by the time `removeSnapshot` ran, so the stack check stopped
  the process there. The stopped checkpoint and restart verification were run
  separately on the original fixture. The runner now retries attachment before
  opening the gate and breaks at `acknowledgeSnapshot` before the thread switch.
* TM-18's first process stopped before preparing the fixture. The next process
  ran the complete offline test with the same run ID.
* TM-19 initially retried an owner-history read before any signed request reached
  the relay. The original work resumed with the relay armed. The SDK reported
  `MAYBE_SENT` with no native code. After the cut, the stopped checkpoint and
  verification ran separately with the first signed request digest blocked and
  just one further broadcast permitted. The test now waits for a retry with a
  receipt before treating it as a broadcast interruption.
* In the first TM-20 run, four checks retried without a completed lookup. A fresh
  process verified the full owner history and the retained state. The emulator
  delayed an overdue job, so the operator triggered that existing Android job
  once. The worker logged the absent ciphertext, scheduled a retry, and another
  process confirmed the same four changes and journal. No replacement request was enqueued.
* The final runner repeated TM-20 on another clone with work
  `d59aaeab-523a-4999-aca8-bcdd68769fa9`. A failed pre-create history read retried
  before the cut. Two fresh processes verified `RETRY_QUEUED` on either side of
  the worker’s successful lookup. The retry ran without operator intervention.
  Both reads matched the original 49 IDs, all four row IDs and values, the
  journal digest and the past-save cutoff. The relay saw one signed request,
  dropped it, and saw no replacement. The separate settings UI fixture also
  passed its queue and restart phases using a simulated retry worker.

**TM-20 passes the safe-hold requirement only.** The four changes remain local
and pending. A missing document may still arrive later. Automatic completion
of this case requires the Platform SDK to persist and resume the original
signed transition. TM-21 remains blocked pending that integration.

The normal testnet debug and focused instrumentation builds, `ktlintCheck`,
Python syntax checks and `git diff --check` passed.

## TM-21 single-document recovery

**2026-12-20 · Blocked at submission.** [Platform #7214](https://github.com/dashpay/platform/pull/7214)
merged at `993efdb74`. The wallet packs several transaction edits into one encrypted
`txMetadata` document. That is still **one** Platform operation. Keep the current
[publisher](../wallet/src/de/schildbach/wallet/service/platform/sdk/SdkTxMetadataPublisher.kt#L106-L135)
and positive-match recovery. Do not add an unrelated operation to reach a minimum batch size.

### Single-create probe

1. The pinned int05 AAR and the cached int06 and int07 AARs each contain
   `DocumentTransactions` and lack the Kotlin batch classes. The following checks used
   the merged Platform source in a disposable checkout.
2. Kotlin 2.1.20 encoded a singleton [`BatchItem.DocumentCreate`](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/batch/BatchItem.kt#L26-L36)
   using the SDK's [JSON encoder](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/batch/BatchJson.kt#L14-L22). The wallet-utils contract,
   `txMetadata` type, `keyIndex`, `encryptionKeyIndex` and synthetic hex `encryptedMetadata`
   survived encoding. The native parser read exactly one item.
3. Passing that JSON to [`platform_wallet_batch_execute`](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-platform-wallet-ffi/src/batch.rs#L176-L214)
   with a mock wallet returned `ErrorInvalidParameter` before signing. The result and error
   envelope were null and the pending list was empty. [Kotlin](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/batch/Batch.kt#L52-L61)
   calls this entry point through [JNI](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-unified-sdk-jni/src/batch.rs#L194-L223).
   The [minimum is two](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-platform-wallet/src/wallet/identity/network/batch/submit.rs#L34-L36) and [Rust checks it again](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-platform-wallet/src/wallet/identity/network/batch/submit.rs#L202-L222)
   in `prepare_batch`. The observed error was
   `a batch takes at least 2 items; send one item with its own call`.

### Restart and duplicate prevention

[`retryPendingBatch`](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/batch/Batch.kt#L63-L97) requires a stored intent.
[Rust](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-platform-wallet/src/wallet/identity/network/batch/submit.rs#L361-L446) resends the recorded transaction and optional witness without
re-signing. A successful broadcast alone does not prove inclusion.
[Single-document create](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/documents/DocumentTransactions.kt#L118-L146) returns confirmed
document JSON. It supplies no pending batch ID. The wallet's [existing journal](../wallet/src/de/schildbach/wallet/service/platform/TxMetadataPublishJournal.kt#L52-L107)
stores a ciphertext hash, row versions and selected fields. It cannot reconstruct the signed
request. Keep those rows pending unless matching contents are found.

The focused native suite passed **20/20** with the Android storage feature enabled
(`cargo test --locked -p platform-wallet-ffi --features shielded --lib batch::tests:: -- --test-threads=1`).
It included 17 upstream tests and three temporary probes for the singleton refusal,
the document result and SQLite recovery. No production SDK code was changed.

As a control, the [upstream retry fixture](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-platform-wallet-ffi/src/batch/tests.rs#L1127-L1207)
was repeated with a file-backed store. The test closed SQLite, opened it under a new
mock wallet handle, found the same intent and observed exactly one mock broadcast
with identical transaction and witness bytes. It remained pending without proof.
This exercises stored batch recovery. It cannot establish a single txMetadata commit
on testnet or recover an earlier hash-only receipt.

### Required Platform change and acceptance test

[dash-wallet-qa PR #9](https://github.com/HashEngineering/dash-wallet-qa/pull/9) documents
the SDK changes, the test-only patch and the restart cases for Kotlin and Swift.

Reuse the pending-batch store and retry path for one wallet-managed document create.
Preserve the single-document proof and confirmed ID. Lowering the count alone is
insufficient. Feeding a synthetic [`VerifiedDocuments` result](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-sdk/src/platform/documents/transitions/create.rs#L298-L310)
to the [batch result encoder](https://github.com/dashpay/platform/blob/993efdb74ce8d1bcd91d5abbe107cd68f804da5b/packages/rs-sdk-ffi/src/batch/result_json.rs#L375-L393)
returned `expected merged batch state`.
The wallet must be able to associate the intent with the original queue snapshot even if
the process exits before the SDK returns.

On a published build, interrupt before node receipt, after acceptance but before the reply,
and during delayed delivery after an empty lookup. Restart the app, compare the signed
bytes for every replay, verify exactly one matching decrypted document and acknowledge
only the original row versions. Preserve intervening edits. No live replay was possible
in this probe because the single create never reached dispatch.

## Work list, in dependency order

### 1. Lock the compatibility contract and test fixtures

- [ ] Verify the legacy wallet-utils system contract (`7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm` on testnet and mainnet) on each supported network and its `keyIndex`, `encryptionKeyIndex`, `encryptedMetadata` fields, 32–4096-byte encrypted payload bound, and `($ownerId, $updatedAt)` index. Confirm that no contract change is needed for existing documents.
- [x] Compare legacy-encoded version 0 CBOR and version 1 protobuf fixtures, multiple-item batches, nondefault key indices, key bytes, envelope layout and transaction ID byte order with the legacy implementation. [Restore field parity](#restore-field-parity-2026-12-15)
- [x] Record a legacy-published testnet fixture with known plaintext and compare it after a [fresh seed restore](#legacy-testnet-write-and-fresh-int05-seed-restore-2026-12-16).
- [ ] Repeat the seed restore comparison with archived legacy documents that have known plaintext. The new live fixture covers version 1 protobuf. Version 0 CBOR has controlled fixture coverage.
- [x] Define the restore acceptance case: more than 100 documents, including more than 100 with the same `$updatedAt`, must all be fetched exactly once per sweep. A restart and a later update must not lose or duplicate metadata.

### 2. Prove the generic document route with the pinned SDK

- [x] Use the pinned AAR on testnet to fetch legacy-readable `wallet-utils.txMetadata` documents through `Documents.search`. Verify contract lookup, `$ownerId` filtering, `$updatedAt ASC` order, document IDs, key indices, `encryptedMetadata` bytes, and the actual FFI JSON shape. Compare IDs and payloads with the legacy client.
- [x] Create a testnet `txMetadata` document through generic `DocumentTransactions.create` using a legacy-compatible encrypted fixture. Confirm the owner, ciphertext and decrypted fields through the legacy client. [Testnet result](#int05-testnet-write-and-legacy-readback-2026-12-15)
- [x] Exercise the published AAR’s numeric `startAt`, timestamp ranges, ID range, and page limit. Compare a 101+ document history with an independent cursor and reproduce a timestamp boundary loss on a full page. See the pagination results above.
- [x] Exercise the restore pager on a controlled 101-document fixture with one `$updatedAt`. Verify two requests, the exclusive ID cursor, and every decrypted memo in order.
- [x] Compare the published int05 identity-slot API and native full-path derivation with the legacy keychain on both networks. Decrypt the confirmed testnet document with the native-derived key. [Key comparison results](#int05-metadata-key-derivation-2026-12-15)
- [x] Record the SDK gap. Generic search, create and native key derivation passed. Android can use the wallet-side Key Wallet adapter with the existing AAR. Production restore uses the int05 key helper and the wallet envelope decoder.

### 3. Request only SDK changes demonstrated by those tests

- [x] Expose an exclusive document-ID cursor for Kotlin generic search. [Platform #6779](https://github.com/dashpay/platform/pull/6779) merged and shipped in the tested int05 AAR.
- [x] Implement the wallet-side metadata-key helper using existing int05 exports and the SDK mnemonic resolver. The key derivation step needs no Platform PR.
- [ ] **If generic create or document JSON fails:** request the smallest signing, field-conversion, or byte-array fix shown by the test. A dedicated encrypted-document SDK API needs separate evidence that the wallet-owned codec cannot meet compatibility or security requirements.
- [ ] If a generic cursor change is made, test Swift `documentList` against that same native FFI and fix its numeric string-to-`UInt32` conversion where it prevents real document-ID pagination. Cover queries with and without a `whereClause`; no Swift app change is assumed here.

### 4. Publish and pin an SDK build only if a change is required

- [x] Verify the published int05 cursor across multiple full pages and within a timestamp tie. See the December 14 mainnet results.
- [x] Base the fix branch on wallet PR #1834, including its int05 pin and registration API adaptations.
- [ ] Verify the **published AAR**, not only Platform source, against each previously failing generic read/create, complete-restore, or key-vector test.
- [ ] If Swift changes, verify its package/build uses the matching native FFI before claiming Swift pagination is fixed.

### 5. Implement the Android txMetadata codec and document adapter

- [x] Use the bound wallet and `SdkTxMetadataKeys.withKey` in the wallet codec to decrypt and decode version 0 CBOR and version 1 protobuf documents. Preserve all present metadata fields, especially memos, fiat exchange rates, tax/payment categories, service, sent time, and gift-card fields. Reject/record malformed or undecryptable documents without losing the rest of the page.
- [x] Implement version 1 protobuf encoding, legacy AES-256-CBC envelope construction with a fresh IV, correct key indices, and document splitting so `encryptedMetadata` stays within the 4096-byte contract maximum. Keep encrypted content opaque to the Platform document API.
- [x] Use generic create for the wallet-utils contract, parse the confirmed ID and verify the owner and revision. Allocate a random derivation index outside the observed indices for that root and the current batch set. Concurrent devices can choose the same index before either write is visible. Each encryption also generates an independent IV.
- [x] Isolate the codec in a JVM module. The read-only diagnostic now uses the same paged SDK reader as restore and reports only counts and status.
- [ ] Finish isolating SDK fetch and create so the complete sync flow can be tested without native code.

### 6. Replace metadata restore and incremental sync in the wallet

- [x] Query the identity's `txMetadata` documents in `$updatedAt ASC` order and exhaust every result page using the continuation proven in section 2 or added in section 3. Use the timestamp only as a **between-sweep high-water mark**. Never advance it from an incomplete page or rely on a timestamp boundary that can skip tied documents.
- [x] Commit each document atomically, preserve local changes and batched SDK lookups, and deduplicate by document and transaction ID. Verify restart and overlap with 101 documents sharing one timestamp. [Device results](#atomic-restore-after-process-death-2026-12-16)
- [x] Rescan once per identity to recover partial imports older than the incremental window. [One-time history scan](#one-time-history-scan-2026-12-16)
- [x] Show restore progress and failures. Verify a failed page cannot report completion, advance the watermark or consume the retry window. [Failure and retry results](#restore-progress-and-page-failures-2026-12-16)
- [x] Persist unreadable document IDs per identity and retry them independently across restarts. Verify one permanently malformed document does not restart the full scan. [Retry results](#unreadable-document-recovery-2026-12-16)
- [ ] Route the existing settings, worker, ticker, and on-demand refresh calls through the new source. Continue to honor wallet reset/cancellation and identity availability gates.

### 7. Replace publishing and retire the legacy dependency

- [x] Route the existing metadata change queue and privacy/save settings through the new encoder and SDK document create. Preserve batching, progress, cancellation between documents, and retry behavior.
- [x] Acknowledge eligible queue rows per confirmed document, retain later batches after a failure, and reconcile ambiguous submissions by ciphertext hash.
- [x] Force-stop the full testnet publish queue after submission and before local acknowledgement. Verify restart recovery, all fields and exactly one document per batch. [Device results](#full-queue-recovery-after-process-death-2026-12-15)
- [x] Disconnect during create, prove the int05 contract fetch failed before broadcast, reconnect, and verify automatic recovery of all four queue rows with no duplicate documents. [Testnet results](#offline-submission-and-reconnect-2026-12-15)
- [x] Drop the connection during a signed broadcast, reconnect and verify both outcomes on int05. Positive confirmation drains the queue with one copy of each batch. A confirmed owner-history read with no match retains the queue and journal. [Testnet results](#disconnect-during-the-signed-broadcast-2026-12-15)
- [x] Display a stable confirmation message during `MAYBE_SENT` retries and a separate message during active checks. Verify the status after a force-stop. [Restart test](#pending-publish-confirmation-2026-12-16)
- [ ] For automatic completion when the first broadcast never arrived, integrate the shared SDK’s durable signed-transition recovery. Persist the operation ID with the original queue snapshot before dispatch and resume that operation after restart. Repeat both disconnect cases against the published SDK on the supported protocol versions. Verify the owner gains exactly one document per batch even if both attempts reach a node.
- [ ] On the next SDK upgrade, check whether Rust reports a retryable `NOT_SENT` for a transport failure during the initial document-create contract fetch. Remove the wallet’s version-specific match when the published AAR provides this signal.
- [x] Remove legacy txMetadata model and codec dependencies from production read and write paths. See [codec verification](#wallet-owned-metadata-codec-2026-12-16).
- [x] Remove legacy identity, identifier and key selection dependencies from txMetadata restore and publishing. See [SDK identity and key selection](#sdk-identity-and-key-selection-2026-12-17).
- [ ] Complete the wider #1540/#1541 dependency removal for other wallet features.

### 8. Verification and rollout gate

- [x] Run the [full wallet testnet debug and codec unit suites](#verification-summary) without filters.
- [ ] Independently [retest all eight Run 71 defects](tx-metadata-run-71-retest.md) on the candidate. Record the build, per-defect disposition and redacted evidence.
- [ ] Complete the three-confirmed-transaction UI and full Past checks, then verify TM-11d with a different registered owner.
- [x] Verify [legacy Android write → int05 seed restore](#legacy-testnet-write-and-fresh-int05-seed-restore-2026-12-16) and [int05 write → legacy Android read](#production-publisher-and-legacy-testnet-readback-2026-12-15) on testnet. Exercise restart, offline recovery and 101 documents sharing one timestamp. Replay of unresolved broadcasts remains a separate rollout gate.
- [x] Verify encrypted document properties, the pending journal and [diagnostic privacy](#diagnostic-privacy-2026-12-16). Confirm that a damaged document does not prevent [later documents and pages](#restore-field-parity-2026-12-15) from being read.
- [ ] Check Swift generic `documentList` with 101+ documents if this work changes the shared query FFI. Separately confirm any iOS txMetadata consumer can read documents written by the new Android codec before declaring cross-client write compatibility.
- [ ] Gate production cutover on a complete restore, decryption/field parity, safe partial-publish recovery, and a verified pinned SDK build. Open and track a Platform PR only for a demonstrated SDK gap; keep the Android work on the canonical `dashpay/dash-wallet` branch.

## Source anchors

- [Pinned Platform native search rejects `start_at`](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/rs-sdk-ffi/src/document/queries/search.rs#L199-L215); [Kotlin `Documents.search` forwards it](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/kotlin-sdk/sdk/src/main/kotlin/org/dashfoundation/dashsdk/queries/PlatformQueries.kt#L1006-L1019).
- [Contact-request cursor implementation](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/rs-sdk/src/platform/dashpay/contact_request_queries.rs#L110-L175); [Swift generic `documentList` cursor conversion](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/swift-sdk/Sources/SwiftDashSDK/FFI/PlatformQueryExtensions.swift#L855-L975).
- [Wallet-utils `txMetadata` index](https://github.com/dashpay/platform/blob/075a0647cd1a0d3647fbe55c52c5b1d941ba0939/packages/wallet-utils-contract/schema/v1/wallet-utils-contract-documents.json#L6-L18), [wallet legacy fetch](https://github.com/dashpay/dash-wallet/blob/d0193cb315f46affd6683cb320affa3abe7a3778/wallet/src/de/schildbach/wallet/service/platform/PlatformSyncService.kt#L1954-L1978), and [wallet branch SDK pin](https://github.com/dashpay/dash-wallet/blob/d0193cb315f46affd6683cb320affa3abe7a3778/build.gradle#L20-L28).
