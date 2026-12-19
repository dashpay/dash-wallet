# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Dash Wallet is an Android application for the Dash cryptocurrency. This is a multi-module Gradle project with the main wallet app and several supporting modules for integrations and features.

## Project Structure

- **wallet/**: Main Android wallet application (Kotlin/Java)
- **common/**: Shared components used across modules
- **features/exploredash/**: Explore Dash feature module
- **integrations/**: Third-party service integrations (Uphold, Coinbase, Maya)
- **integration-android/**: Library for integrating Dash payments into other apps
- **sample-integration-android/**: Example integration app
- **market/**: App store materials

## Build Commands

### Development Builds (Testnet)
```bash
# Clean and build testnet debug version
./gradlew clean assemble_testNet3Debug -x test

# Install testnet debug build to device
adb install wallet/build/outputs/apk/dash-wallet-_testNet3-debug.apk
```

### Production Builds
```bash
# Build production release (requires proper signing keys and configuration)
./gradlew assembleProdRelease

# Build all flavors
./gradlew clean build assembleProdRelease
./gradlew clean build assemble_testNet3Release
./gradlew clean build assembleProdDebug
./gradlew clean build assemble_testNet3Debug
```

### Testing & Quick Builds
```bash
# Quick compilation check (fastest)
./gradlew :wallet:compile_testNet3DebugKotlin

# Compile specific build variant  
./gradlew :wallet:assemble_testNet3Debug

# Run unit tests
./gradlew :wallet:test_testNet3DebugUnitTest

# Run all tests and build
./gradlew build
```

### BIP70 payment-request testing (device/emulator)

`scripts/bip70-test-server.py` (stdlib Python, no dependencies) serves a
local BIP70 invoice and acks the returned Payment — the fastest way to
exercise the scanned-invoice flow (`PaymentProtocolFragment`: fetch →
preview → confirm → Payment POST → ACK) end to end. By default the invoice
pays 0.01 tDASH back to the Dash testnet faucet
(`yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U`); pass your own receive address for a
fee-only self-pay.

```bash
# Terminal 1: serve the invoice (defaults: faucet address, 0.01 tDASH, :8330)
python3 scripts/bip70-test-server.py

# Terminal 2: bridge the port and open the invoice in the wallet
adb reverse tcp:8330 tcp:8330
adb shell am start -a android.intent.action.VIEW \
    -d "dash:?r=http://127.0.0.1:8330/invoice" hashengineering.darkcoin.wallet_test
```

Post-cutover (`CUT_OVER`) watch logcat for `l1DeferredBuild` when the
preview opens (SDK builds + reserves the tx, exact fee shown) and
`l1DeferredBroadcast` of the same txid after confirm — see
`SendCoinsTaskRunner.directPayViaSdk`. The server can reply `nack` (edit
`do_POST`) to exercise the reservation-release path.

### Code Quality
```bash
# Format Kotlin code with ktlint
./gradlew ktlintFormat
```

## Architecture

### Design Pattern
The app follows **MVVM (Model-View-ViewModel)** architecture with the following conventions:

1. **ViewModels** should use a single `UIState` data class rather than multiple separate flows
2. Use `StateFlow` (not `LiveData`) for asynchronously updated fields
3. Use private mutable `_uiState` with public immutable `uiState` via `asStateFlow()`
4. ViewModels are annotated with `@HiltViewModel` and use Dagger Hilt for dependency injection

### Key Technologies
- **Language**: Kotlin (primary), Java (legacy code)
- **UI**: Android Views with ViewBinding (no Data Binding), Jetpack Compose for newer components (new UI must be Compose)
- **Dependency Injection**: Dagger Hilt
- **Database**: Room with SQLite
- **Networking**: Retrofit, OkHttp
- **Architecture Components**: ViewModel, LiveData/StateFlow, Navigation Component
- **Cryptocurrency**: the Dash Platform Kotlin SDK (Rust over JNI) owns L1 after the cutover; dashj (bitcoinj fork) still
  holds the seed and legacy types. See `docs/code-knowledge/00-project-map.md` §2

### Module Dependencies
- Main wallet module depends on common, features, and integration modules
- Uses the Dash Platform Kotlin SDK for L1 and Platform after the cutover. dashj remains for the seed and legacy types,
  and as an opt-in sync diagnostic
- Firebase for analytics and crash reporting
- Material Design components for UI

## Key Configuration Files

### Required for Full Build
- `wallet/google-services.json` - Firebase services configuration
- `service.properties` - API keys for Uphold and Coinbase integrations
- `local.properties` - Support email and Google Maps API keys

### Development Setup
- Set build variant to required flavor (e.g., `_testNet3Debug` for testnet development)
- Android SDK Build Tools version 35+ and NDK required
- Uses Gradle 8.13 (AGP 8.13.2) with Kotlin 2.1.0

### Build Flavors
- **prod**: Production mainnet build (non-debuggable, ProGuard optimized)
- **_testNet3**: Development testnet build (debuggable, world-readable wallet file)

## Test Structure
- Unit tests: `wallet/test/` directory
- Uses JUnit for testing framework
- Key test files include ViewModelTest classes and utility tests

## Development Notes
- Testnet builds use world-readable wallet files for debugging
- Production builds have protected wallet files and are space-optimized
- The app supports both mainnet and testnet Dash networks
- Exchange rate data comes from multiple sources (CTX, BitPay, Dash Central, etc.)
- Supports NFC for Dash payment requests
- After the cutover, L1 (balance, history, sends) belongs to the Kotlin SDK. The dashj wallet is still loaded on every
  launch for its seed and legacy types

## Commit messages and PR titles
Use Conventional Commits, `type(scope): description`, with the types listed in `.github/CONTRIBUTING.md`, preferring
the scopes listed there. Don't start the description with an uppercase letter or end it with a period. Never put a Jira
key (e.g. `MO-1111`) in a PR title or a commit's first line, scope included; put it in the body as `Jira: MO-1111`. PR
titles and commit subjects are checked in CI by `.github/workflows/pr-title.yml`.

## Before pushing a PR branch
PRs are reviewed by thepastaclaw, which approves only at zero findings and carries every finding forward across pushes.
Run `/pre-review` (`.claude/skills/pre-review/`) on the committed branch first: the same model with the bot's
prompts, findings verified and fixed by class. It needs the Codex CLI with access to ChatGPT (`codex login`, or
`CODEX_API_KEY`; see `.claude/skills/pre-review/README.md`). Turn on its push gate (a git pre-push hook) for a
clone with `.claude/skills/pre-review/prereview.sh --install`.

## Code knowledge (read before writing v12 code)
`docs/code-knowledge/` distils every thepastaclaw/coderabbitai finding on the v12 PRs and a map of the code:
[`checklist.md`](docs/code-knowledge/checklist.md) before pushing, [`README.md`](docs/code-knowledge/README.md) for the
rules by area (fail-closed reads, concurrency, durability, money/SDK, lifecycle, security, testing, style, review bots)
and [`00-project-map.md`](docs/code-knowledge/00-project-map.md) for what to read before touching an area.
