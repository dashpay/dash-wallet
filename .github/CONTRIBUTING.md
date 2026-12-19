# Contributing Guidelines

We use Kotlin and Java for developing this app.  Java is used on legacy components
and the underlying dashj library. New features are written in Kotlin.

General information on developing conventions can be found at [AOSP Java Code Style
for Contributors](https://source.android.com/setup/contribute/code-style).

While our code style is not enforced by git, please use the Code | Reformat Code
command in Android Studio.

## Commit messages and PR titles

Commits and pull request titles follow the [Conventional Commits
specification](https://www.conventionalcommits.org/en/v1.0.0/):

    <type>(<optional scope>): <description>

For example, `fix(coinbase): keep the USDC address field when the keyboard closes`.
PR titles are checked by the [PR title workflow](workflows/pr-title.yml). PRs are
squash-merged, so the PR title becomes the commit message on `master`.

- The description doesn't start with an uppercase letter and doesn't end with a period.
- Don't put a Jira key (`MO-1111`, `NMA-...`, `DMD-...`, `DW-...`) in the PR title or in the first
  line of a commit message. Put it in the PR description or the commit body instead, for
  example `Jira: MO-1111`. CI checks the PR title and every commit's first line.
- A breaking change gets `!` after the type or scope, as in `feat(dashpay)!: ...`.
- Use the body to explain *why* the change was made; the diff shows *what*.
- Keep commits atomic. Don't mix formatting fixes or moved code with real changes.
- In a PR with a single commit, that commit's message is checked like the title, because a
  squash merge may use it instead.
- A PR labelled `bot` skips the title check. For work in progress, open a draft PR.

**Types:** `feat`, `fix`, `docs`, `style`, `refactor`, `perf`, `test`, `build`, `ci`,
`chore`, `revert`.

**Scopes** are optional, and CI accepts any scope. Leave the scope out when a change spans
many areas. Prefer one of these names, and don't invent variants of them (for example,
write `explore-dash`, not `explore` or `exploredash`). For an area not listed, use a short
lowercase name:

| Scope | Area |
|---|---|
| `wallet` | Core wallet: send, receive, balances, transaction history |
| `payments` | Payment flows, including internal transfers between balances |
| `sync` | Blockchain sync and background sync jobs |
| `ui` | Shared UI, styling and design updates |
| `send` | The send flow |
| `sdk` | The Dash Platform Kotlin SDK integration |
| `cutover` | The move of L1 from dashj to the Kotlin SDK |
| `shielded` | Shielded (private) balances |
| `startup` | App startup and wallet loading |
| `invites` | DashPay invitations |
| `dashpay` | Usernames, identities, contacts, invitations |
| `connect` | DashConnect |
| `voting` | Username voting |
| `coinjoin` | CoinJoin mixing |
| `explore-dash` | Explore Dash (`features/exploredash`) |
| `dashspend` | DashSpend gift cards |
| `dashdirect` | DashDirect |
| `coinbase` | Coinbase integration |
| `uphold` | Uphold integration |
| `crowdnode` | CrowdNode integration |
| `maya` | Maya integration |
| `dash-dex` | Dash DEX swaps |
| `topper` | Topper |
| `zenledger` | ZenLedger |
| `widget` | Launcher widgets |
| `scan` | QR scanning |
| `devnet` | Devnet builds |
| `common` | The `common` module |
| `integration-android` | The `integration-android` library |
| `fastlane` | Fastlane and store metadata |
| `deps` | Dependency updates |
| `claude` | Claude Code configuration and skills |

When a new area gets a scope that will be used again, add it to this table.

## Questions and translations

However if you've got a question or would like to start a discussion, please post to
[GitHub Issues](https://github.com/dashevo/dash-wallet/issues).

If you would like to contribute language translations, we prefer if you use our
[Transifex project](https://www.transifex.com/dash/dash-wallet/). Languages will be
synced from there regularly.
