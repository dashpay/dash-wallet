---
name: pre-review
description: Review this branch the way thepastaclaw will, before pushing it — GPT-6.1 "Sol" (the bot's own model) through the Codex CLI with the bot's public review prompts over merge_base..HEAD, then verify each finding against the code and fix the whole class of each one. Use before every push of a PR branch, when the user says "pre-review", "review before push", "will PastaClaw approve this", or when a push is denied by the pre-review gate.
---

# pre-review

thepastaclaw reviews the whole PR range on its first pass, then each pushed commit against the findings it carries
forward, and approves only when nothing is left at any severity: blocking, suggestion or nitpick. Most later-round
findings sit on code written to fix the earlier ones. So review the whole range (this skill's choice: the net diff
is what lands) with the same model and the same rules first, and push only when it is clean.

The review runs in `.claude/skills/pre-review/prereview.sh`. It caches the verdict per commit, so a push right
after a clean review is instant. The push gate (below) checks that cache.

## Run it

1. Commit first. The review covers `merge-base(origin/master, HEAD)..HEAD`, committed work only. For a PR into
   another branch, set `PREREVIEW_BASE=origin/<branch>`.
2. Start the review **in the background**, because it takes a few minutes and is longer than a Bash call may wait:
   ```bash
   .claude/skills/pre-review/prereview.sh
   ```
   Use `run_in_background: true` and wait for it to finish. Do not poll it.
3. If it exits 2 (not reviewed), the message says why: the Codex CLI is missing, it has no access to ChatGPT,
   the login does not serve the model, or the model's commands did not run. Tell the user how to set it up (`README.md` → Setup: `codex login`
   with a ChatGPT plan, `CODEX_API_KEY`, or a provider in Codex's config) and stop. Never ask for the key in the
   chat or write it anywhere. Do not review the range yourself under its name: a Claude review shares Claude's
   blind spots, which is why this runs on the bot's model.

## Act on it

The report is printed and kept in `~/.cache/prereview/<sha>.md`; `--status` shows the verdict of HEAD.

- **Verify every finding** against the code at HEAD: open the lines and walk the sequence it describes. Drop a
  finding the code does not support, and say why. Keep one even if it looks unlikely. **Never lower a severity**:
  the bot's verifier is this model, and on #1645/#1654/#1666 four of its six blockers were findings our reports
  carried as suggestions, two of them downgraded from the model's own blocking. A finding is dropped only on
  evidence: a test its sequence cannot make pass, or the bytecode of the dependency the module *resolves* — which
  is neither the version `build.gradle` declares nor the newest jar in the Gradle cache. Ask Gradle, per module and
  variant configuration (an Android module has no default `compileClasspath`):
  `./gradlew :<module>:dependencyInsight --configuration <variant>RuntimeClasspath --dependency <group:artifact>`,
  e.g. `./gradlew :wallet:dependencyInsight --configuration _testNet3DebugRuntimeClasspath --dependency
  androidx.paging:paging-common`; then `javap` on that jar, resolved version noted. On #1666 both sides argued
  from a file (`build.gradle` says 3.1.1; a 3.3.2 jar sat in the cache) and the command answers 3.3.2 — Room 2.7.1
  lifts the whole `androidx.paging` atomic group. An argument is not evidence.
- **Fix the class, not the line.** Name the rule each finding breaks, then `git grep` every other place it must
  hold: callers, legacy / resume / retry / restore / background paths, the other screen that shows the same value.
  A sibling the review did not name is the next round's finding.
- **Prefer narrowing or reverting to adding a mechanism.** A new cap, latch, mutex or persistence layer is
  reviewed again at funds-safety depth. A fix that needs a new field, flag, captured value or latch is a design
  decision, not a fix round: write the alternative down and ask the user to take it to the maintainer on the PR
  before coding it (#1653: one cache, four rounds, a count → an id set → a v3 fingerprint → a v4 digest; #1654:
  "two decimals" → 21 commits, one mechanism per round; the maintainer's stated design was the one that held).
- **Suggestions and nitpicks count.** Any open one withholds the bot's approval, and most are cheap.
- Show the user a table (severity · file:line · finding · verified? · fix) before you change code, and follow the
  repository's conventions (CLAUDE.md, `.claude/agents/DEVELOPMENT-PATTERNS.md`).
- After the fixes, commit and run the review again. The new commit is a new range, and this second round is not
  optional once the first found a blocker: on #1670 round 1 found three blockers, the fix went out unreviewed, and
  the bot's first blocker sat on a line of that fix commit (`ConnectAvailability.kt`, `1d216ed3e`). **At most two
  rounds per push.** A fix adds code, and the next round reads that code with the same eyes: on a long-running change the
  rounds stop converging (this skill's own branch took 9 rounds on one of the bot's findings, each round a real
  but smaller hole in the previous fix). After the second round, push what is there and let thepastaclaw be the
  judge — its round is cheaper than ours, it runs four passes, and it carries findings forward anyway. Say in
  the PR what the last round still listed.
- A pre-existing problem the change neither introduced nor is responsible for is not a finding: the bot leaves
  those out too, so drop it. A finding that IS in scope but that the user decides to defer needs a tracking issue
  linked on the PR, or the bot keeps reporting it — an "open items" list in the PR description is not a deferral
  (#1662: four of the bot's eight blockers were the items the description had listed as known and not addressed).
  Draft that issue for the user; do not open it yourself.

## Scope

This reviews **our own branches before we push them**. The branch is code the developer already builds and runs here,
so it is not treated as hostile: Codex runs with the developer's login and Codex config. The isolation the script
does apply (permission profile, environment allowlist, MCP servers and other out-of-sandbox capabilities off) is
defence in depth, not a sandbox for hostile code. A finding of the class "a branch written to attack the reviewer
escapes the review's isolation" is outside this scope: answer it with that, per rule 4 below, rather than adding
another isolation layer. A defect that breaks the review for an ordinary user (it fails to start, it loses the
login) is in scope and gets fixed.

## The rules of the loop

1. **Only the PR's own code.** A finding on code this change does not touch is not fixed quietly: answer the
   reviewer with why it is not this change's concern. (Its scope rule says a change is responsible for a sibling
   path it affects — then either fix that path or argue the point, on the thread.)
2. **At most two local rounds per push** (a third only when the user asks for it). When each round finds holes in
   the previous fix, get out with the smallest change, or ask the user what to do next.
3. **Locally, every blocking finding and every suggestion that is a few lines of existing code.** The bot approves
   only at zero findings of every severity, and its verifier upgrades about half of what this report calls a
   suggestion (4 of 6 blockers on #1645/#1654/#1666 were our suggestions). A larger suggestion is deferred with a
   tracking issue linked on the PR, in the same push. Nitpicks wait for the bot's own round.
4. **Push back when a comment is not about our code or does not matter in our case**: reply with the reasons,
   do not resolve the thread — the bot re-checks on reply.
5. **The narrowest fix, never a new mechanism for a suggestion.** Fix a bot's suggestion only when it is a line or
   two of the existing code; otherwise answer it and defer. On this skill's own PR, two of the three blockers of a
   round came from the previous round's suggestion fixes.
6. **A new mechanism is a design decision.** A fix that needs a new field, flag, captured value or latch stops here:
   the alternative goes to the user, and to the maintainer on the PR, before anyone codes it (see "Act on it").

Pushing is the user's call. Push only when asked.

## The push gate (per clone, opt-in)

```bash
.claude/skills/pre-review/prereview.sh --install     # on: a git pre-push hook (a copy under .git/hooks)
.claude/skills/pre-review/prereview.sh --uninstall   # off
```
With the gate on, a push to dash-wallet needs, for each pushed ref's tip, a review with no blocking findings of
exactly its range over `origin/master` (or `PREREVIEW_BASE`) — one review covers the commits in between; a base that
moved means a new review. From a terminal the hook runs a
missing review itself. From a non-interactive shell (Claude Code included) it refuses at once and says to run the
review first: then run this skill and push again. `git push --no-verify` is the deliberate bypass. Run
`--install` again after this script changes, because the hook is a copy.
