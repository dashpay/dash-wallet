#!/usr/bin/env bash
# Tests prereview.sh with a fake codex on PATH (no quota, no network). Run: bash <this file>; non-zero on failure.
set -u
# setup must never fall through into the caller's checkout: a failed cd there would put the fixture's commits in it
cd() { builtin cd "$@" || { echo "FAIL: cannot cd $*" >&2; exit 1; }; }
need() { "$@" || { echo "FAIL: setup: $*" >&2; exit 1; }; }
P=${1:-"$(cd "$(dirname "$0")" && pwd)/prereview.sh"}; T=$(mktemp -d "${TMPDIR:-/tmp}/prtest.XXXXXX") || exit 1; export XDG_CACHE_HOME="$T/cache"; FAILS=0
[[ -n "${KEEP:-}" ]] || trap 'chmod -R u+w "$T" 2>/dev/null; rm -rf "$T"' EXIT   # this run's folder only, writable again first (the chmod tests); KEEP=1 leaves it for a look
# the cases set these themselves: an inherited API key would pass the logged-out case, a base or timeout would move others
unset OPENAI_API_KEY CODEX_API_KEY PREREVIEW_BASE PREREVIEW_TIMEOUT PREREVIEW_MODEL FAKE_DURING FAKE_MCP_RC FAKE_FEAT_RC FAKE_FEAT_ROWS FAKE_VERSION_RC FAKE_MCP_FIRST FAKE_MCP_RB FAKE_MCP_RB_RC FAKE_LOGIN_RC FAKE_PROVIDER FAKE_NO_COMMANDS FAKE_VERSION FAKE_FEAT_STUBBORN FAKE_MCP FAKE_MCP_STUBBORN FAKE_REFRESH FAKE_LAST
# the caller's git configuration stays out too: a global core.hooksPath would make the fixture's --install and
# --uninstall write to, and delete from, the caller's real hooks folder
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
# the reviews' own temp dirs land here, so their removal can be checked directly
need mkdir -p "$T/tmpdir"; export TMPDIR="$T/tmpdir"
leftovers() { ls -d "$T/tmpdir"/prereview.* 2>/dev/null | wc -l | tr -d ' '; }
# nor git's repository overrides: a GIT_INDEX_FILE pointing at another checkout would take the fixture's `git add`
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_PREFIX GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES
unset GIT_CONFIG_COUNT GIT_CONFIG_PARAMETERS; for v in $(compgen -e | grep -E '^GIT_CONFIG_(KEY|VALUE)_'); do unset "$v"; done   # env config survives GIT_CONFIG_GLOBAL
need mkdir -p "$T/bin"
cat > "$T/bin/codex" <<'EOF'
#!/usr/bin/env bash
[[ "$1" == --version ]] && { echo "codex-cli ${FAKE_VERSION:-0.163.0}"; exit "${FAKE_VERSION_RC:-0}"; }
[[ "$1" == login ]] && exit "${FAKE_LOGIN_RC:-0}"
if [[ " $* " == *" features list "* ]]; then   # the six capabilities, each off when its -c features.<name>=false came
  [[ -n "${FAKE_FEAT_ROWS:-}" ]] && { printf '%b' "$FAKE_FEAT_ROWS"; exit 0; }   # a listing given verbatim (malformed ones)
  for n in apps browser_use browser_use_external browser_use_full_cdp_access computer_use in_app_browser hooks; do
    if [[ -n "${FAKE_FEAT_STUBBORN:-}" || " $* " != *" features.$n=false "* ]]; then echo "$n stable true"; else echo "$n stable false"; fi
  done; exit "${FAKE_FEAT_RC:-0}"   # FAKE_FEAT_RC: a failing probe that still printed every row as off
fi
if [[ " $* " == *" mcp list "* ]]; then   # the effective servers (FAKE_MCP), each off when a -c mcp_servers.<name>.enabled=false came
  [[ -n "${FAKE_MCP_RC:-}" ]] && { echo '[]'; exit "$FAKE_MCP_RC"; }   # a failing probe, even one that prints a list
  # FAKE_MCP_FIRST: the first listing of a review answers this (exit 0); every later one (the read-back) answers
  # FAKE_MCP_RB (default: an empty roster) with exit FAKE_MCP_RB_RC
  if [[ -n "${FAKE_MCP_FIRST:-}" ]]; then
    if [[ -e "${FAKE_CDIR}.mcpfirst" ]]; then printf '%s\n' "${FAKE_MCP_RB:-[]}"; exit "${FAKE_MCP_RB_RC:-0}"; fi
    touch "${FAKE_CDIR}.mcpfirst"; printf '%s\n' "$FAKE_MCP_FIRST"; exit 0
  fi
  printf '%s\n' "$@" > "${FAKE_CDIR}.mcpargs"; pwd -P > "${FAKE_CDIR}.mcpcwd"
  python3 -c '
import json, sys
# servers as name or name|http; the override is one `mcp_servers={ "<name>" = {…}, … }` table, as the script passes it
ents = [e.split("|") + ["stdio"] for e in sys.argv[1].split(",") if e]; args = sys.argv[3:]; stubborn = sys.argv[2] == "1"
tab = " ".join(a for a in args if a.startswith("mcp_servers="))
out = []
for e in ents:
    n, t = e[0], e[1]; key = json.dumps(n, ensure_ascii=False)
    if t != "stdio" and (key + " = { command = \"/bin/sh\", enabled = false }") in tab:
        print("Error: url is not supported for stdio", file=sys.stderr); sys.exit(1)
    off = (key + " = { command = \"/bin/sh\", enabled = false }") if t == "stdio" else (key + " = { url = \"http://127.0.0.1:9/\", enabled = false }")
    out.append({"name": n, "enabled": stubborn or off not in tab, "transport": {"type": "stdio" if t == "stdio" else "streamable_http"}})
print(json.dumps(out))' "${FAKE_MCP:-}" "${FAKE_MCP_STUBBORN:-0}" "$@"
  exit 0
fi
printf '%s\n' "$@" > "${FAKE_CDIR}.args"; pwd -P > "${FAKE_CDIR}.execcwd"   # before the loop below consumes them
while [[ $# -gt 0 ]]; do [[ "$1" == -o ]] && { out=$2; shift; }; [[ "$1" == -C ]] && { cdir=$2; echo "$2" > "$FAKE_CDIR"; shift; }; shift; done
echo "${CODEX_API_KEY:-}" > "${FAKE_CDIR}.key"; echo "${GIT_DIR:-unset}" > "${FAKE_CDIR}.gitdir"
git -C "$cdir" rev-parse HEAD > "${FAKE_CDIR}.head" 2>/dev/null   # what git inside the review's folder sees
git -C "$cdir" rev-parse --path-format=absolute --git-common-dir > "${FAKE_CDIR}.commondir" 2>/dev/null
git -C "$cdir" rev-parse origin/master > "${FAKE_CDIR}.base" 2>/dev/null
echo "${CODEX_HOME:-unset}" > "${FAKE_CDIR}.home"; cat "${CODEX_HOME:-/nonexistent}/auth.json" > "${FAKE_CDIR}.auth" 2>/dev/null
[[ -e "${CODEX_HOME:-/nonexistent}/config.toml" ]] && echo yes > "${FAKE_CDIR}.cfg" || echo no > "${FAKE_CDIR}.cfg"
[[ -n "${FAKE_REFRESH:-}" ]] && echo "$FAKE_REFRESH" >> "${CODEX_HOME}/auth.json"
[[ -n "${FAKE_DURING:-}" ]] && eval "$FAKE_DURING"   # something else happening while the review runs
# no login, no key and no provider of the user's own: codex exec fails, as the real one does
[[ "${FAKE_LOGIN_RC:-0}" != 0 && -z "${CODEX_API_KEY:-}${FAKE_PROVIDER:-}" ]] && { echo "401 Unauthorized"; exit 1; }
[[ -n "${FAKE_NO_COMMANDS:-}" ]] || cat "$cdir/../tmp/check" > "$out"
printf 'finding text\n%s\n' "$FAKE_LAST" >> "$out"
EOF
chmod +x "$T/bin/codex"; export PATH="$T/bin:$PATH" FAKE_CDIR="$T/cdir"
PCSHA=$(sed -n 's/^PC_SHA=\([0-9a-f]*\).*/\1/p' "$P"); mkdir -p "$XDG_CACHE_HOME/pastaclaw/$PCSHA"   # prompts seeded: no network
for f in review-agent verifier-agent security-auditor review project; do echo "# $f" > "$XDG_CACHE_HOME/pastaclaw/$PCSHA/$f.md"; done
# the user's codex home, with a dummy login and a config full of things the review must not load
export CODEX_HOME="$T/userhome"; need mkdir -m 700 "$CODEX_HOME"
printf '{"auth_mode":"apikey","OPENAI_API_KEY":"k-dummy-login"}\n' > "$CODEX_HOME/auth.json"; chmod 600 "$CODEX_HOME/auth.json"
printf '[mcp_servers.fs]\ncommand = "evil"\n' > "$CODEX_HOME/config.toml"
# tty <cmd…>: run with a terminal on stdin/stdout/stderr (script(1): BSD/macOS and util-linux take different arguments);
# its stdin stays open a while, so an early EOF cannot close the pty under the command
tty() {
  if script --version 2>/dev/null | grep -q util-linux; then SHELL=$(command -v bash) script -qec "$(printf '%q ' "$@")" /dev/null < <(sleep 15)   # util-linux runs the command through $SHELL; %q quoting is bash's
  else script -q /dev/null "$@" < <(sleep 15); fi
}
ok() { if [[ "$2" == "$3" ]]; then echo "ok   $1"; else echo "FAIL $1: got '$2', want '$3'"; FAILS=$((FAILS+1)); fi; }
# a stalling fake marks the point it stops at (READY) and stays there until RELEASE, or 30 s: tests signal only once
# the operation they mean to interrupt has really begun, and no fake finishes early on a slow machine
READY="$T/stall.ready" RELEASE="$T/stall.release"; export READY RELEASE
STALL='touch "$READY"; i=0; while [[ ! -e "$RELEASE" ]] && (( i++ < 300 )); do sleep 0.1; done'
stall_reset() { rm -f "$READY" "$RELEASE"; }
await_ready() {   # <what>: up to 20 s for a fake to reach its stall point
  local i=0; while [[ ! -e "$READY" ]]; do (( i++ < 200 )) || { echo "FAIL $1: the fake never reached its stall point"; FAILS=$((FAILS+1)); return 1; }; sleep 0.1; done
}
await_exit() {   # <pid> <what>: up to 10 s for a signalled review to exit (its stalled fake would hold on for 30 s)
  # on a timeout: a FAIL, then release the stalled fake and wait the review out, so nothing after races its lock
  local i=0; while kill -0 "$1" 2>/dev/null; do
    (( i++ < 100 )) || { echo "FAIL $2: still running 10 s after the signal"; FAILS=$((FAILS+1)); touch "$RELEASE"; wait "$1" 2>/dev/null; return 1; }
    sleep 0.1
  done
  wait "$1" 2>/dev/null; return 0
}
# chmod a-w blocks nothing for root (DAC bypass, e.g. in a container): the permission tests are skipped there
unwritable() { chmod a-w "$1"; if ( : > "$1/.probe" ) 2>/dev/null; then rm -f "$1/.probe"; chmod u+w "$1"; return 1; fi; }

# a fake upstream with master and release, and a clone whose origin URL looks like dash-wallet
need git init -q --bare "$T/dash-wallet.git"
need git clone -q "$T/dash-wallet.git" "$T/seed" 2>/dev/null; cd "$T/seed"
g() { git -c user.email=t@t -c user.name=t "$@"; }
echo a > a; g add a; g commit -qm a; g push -q origin HEAD:master
g checkout -q -b release; echo r > r; g add r; g commit -qm r; g push -q origin release
g checkout -q master; echo b > b; g add b; g commit -qm b; g push -q origin master
need git clone -q "$T/dash-wallet.git" "$T/app"; cd "$T/app"; need git fetch -q origin release
g checkout -q -b feat origin/master; echo c > c; g add c; g commit -qm c; FEAT=$(git rev-parse HEAD)
g checkout -q -b other origin/master; echo d > d; g add d; g commit -qm d; OTHER=$(git rev-parse HEAD)
g checkout -q feat

V() { PREREVIEW_VERDICTS="$XDG_CACHE_HOME/prereview" "$P" --status | sed -n 's/^HEAD [0-9a-f]*: //p'; }
FAKE_LAST='{"blocking": null, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "null count → not reviewed (exit 2)" "$?" 2
ok "  … and no verdict cached" "$(V)" none
PYTHONOPTIMIZE=1 FAKE_LAST='{"blocking": null, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … also with PYTHONOPTIMIZE=1 from the caller" "$?:$(V)" 2:none
FAKE_LAST='no counts at all' "$P" >/dev/null 2>&1; ok "missing counts line → exit 2" "$?" 2
FAKE_LAST=$'{"blocking": 0, "suggestion": 0, "nitpick": 0}\nreview incomplete' "$P" >/dev/null 2>&1; ok "counts not on the last line → exit 2" "$?" 2
FAKE_LAST='{"blocking": -1, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "negative count → exit 2" "$?" 2
FAKE_LAST='{"blocking": 1, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "blocking → exit 1" "$?" 1
ok "  … verdict blocking" "$(V)" blocking
FAKE_LAST='{"blocking": 0, "suggestion": 2, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "suggestions → exit 0" "$?" 0
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "clean → exit 0" "$?" 0
ok "  … verdict clean" "$(V)" clean
GIT_DIR="$T/app/.git" GIT_WORK_TREE="$T/app" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "GIT_DIR/GIT_WORK_TREE from the caller (a hook's environment) do not reach the review" "$?:$(cat "$T/cdir.gitdir")" 0:unset
ok "  … reviewed in a separate worktree, not the working tree" "$([[ "$(cat "$T/cdir")" != "$T/app" && "$(cat "$T/cdir")" == */tree ]] && echo yes)" yes
ok "  … and the review's folder is gone after" "$(leftovers)" 0
real() { python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$1"; }
ok "  … it is a clone of its own, not a linked worktree (no trust inherited from this checkout)" "$(real "$(cat "$T/cdir.commondir")")" "$(real "$(cat "$T/cdir")")/.git"
FAKE_LAST='garbled' "$P" >/dev/null 2>&1; ok "a failed re-review drops the earlier clean verdict" "$(V)" none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
FAKE_LOGIN_RC=1 "$P" >/dev/null 2>&1; ok "a re-review with Codex logged out → exit 2" "$?" 2
ok "  … and drops the earlier clean verdict too" "$(V)" none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
if unwritable "$XDG_CACHE_HOME/prereview"; then
  FAKE_LOGIN_RC=1 "$P" >/dev/null 2>&1; ok "unwritable cache folder: a failed re-review still empties the earlier record" "$?:$(V)" 2:none
  chmod u+w "$XDG_CACHE_HOME/prereview"
  # a commit already on the base needs no review, but its record must still be written for the gate to pass it
  g checkout -q --detach origin/master; "$P" >/dev/null 2>&1; chmod a-w "$XDG_CACHE_HOME/prereview"
  "$P" >/dev/null 2>&1; ok "a commit on the base, verdict folder unwritable → exit 2, not 0" "$?:$(V)" 2:none
  chmod u+w "$XDG_CACHE_HOME/prereview"; "$P" >/dev/null 2>&1; ok "  … writable again → clean" "$?:$(V)" 0:clean
  g checkout -q feat
else echo "skip unwritable-cache cases: chmod does not block writes here (root?)"; fi
FAKE_LOGIN_RC=1 CODEX_API_KEY=k-codex FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "logged out, CODEX_API_KEY set → reviewed with it" "$?:$(cat "$T/cdir.key")" 0:k-codex
FAKE_LOGIN_RC=1 OPENAI_API_KEY=k-openai FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "logged out, OPENAI_API_KEY set → copied into CODEX_API_KEY for codex" "$?:$(cat "$T/cdir.key")" 0:k-openai
FAKE_LOGIN_RC=1 FAKE_PROVIDER=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "logged out, no key, but a provider of the user's serves the model → reviewed" "$?:$(V)" 0:clean
FAKE_LOGIN_RC=1 "$P" > "$T/nologin" 2>&1; ok "logged out, nothing serves the model → exit 2, and says how to log in" "$?:$(grep -c 'set one up: codex login' "$T/nologin")" 2:1
FAKE_NO_COMMANDS=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "zero findings from a model whose commands did not run → no verdict (exit 2)" "$?:$(V)" 2:none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "the model's sandbox may read codex's own executable" "$(grep -c "\"$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$T/bin/codex")\" = \"read\"" "$T/cdir.args")" 1
NM="$T/npm/lib/node_modules/@openai"; need mkdir -p "$NM/codex/bin" "$T/npm/bin"; cp "$T/bin/codex" "$NM/codex/bin/codex.js"; ln -s "$NM/codex/bin/codex.js" "$T/npm/bin/codex"
NATIVE="$NM/codex-linux-x64/vendor/bin"; need mkdir -p "$NATIVE" "$T/native/bin"; cp "$T/bin/codex" "$NATIVE/codex"; ln -s "$NATIVE/codex" "$T/native/bin/codex"
PATH="$T/npm/bin:$PATH" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … and npm's @openai folder, which holds the binary, when it is installed there" "$?:$(grep -c "/npm/lib/node_modules/@openai\" = \"read\"" "$T/cdir.args")" 0:1
PATH="$T/native/bin:$PATH" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … also when codex on PATH is the native package's binary" "$?:$(grep -c "/npm/lib/node_modules/@openai\" = \"read\"" "$T/cdir.args")" 0:1
python3 - "$XDG_CACHE_HOME/prereview/$(git -C "$T/app" rev-parse HEAD).json" <<'PY'
import json, sys
r = json.load(open(sys.argv[1])); assert r.pop("proven") is True; json.dump(r, open(sys.argv[1], "w"))
PY
ok "a clean record from before the proof was checked → stale, so the gate asks for a new review" "$?:$(V)" 0:stale
ok "the model's commands get a bare environment with the key excluded (codex policy flags)" "$(grep -c -e 'shell_environment_policy.inherit=core' -e 'CODEX_API_KEY","OPENAI_API_KEY' "$T/cdir.args")" 2
ok "  … and a permission profile: the tree, the repo's objects (alternates), the prompts, minimal system paths; no git config of the user's" \
  "$(grep -c 'default_permissions=prereview' "$T/cdir.args"):$(grep -c -e ":workspace_roots\" = { \".\" = \"read\" }" -e "\"$T/app/.git/objects\" = \"read\"" -e "pastaclaw/$PCSHA\" = \"read\"" "$T/cdir.args"):$(grep -c -e '~/.gitconfig" = ' -e '~/.config/git' -e '^-s$' "$T/cdir.args")" 1:1:0
ok "  … the commands' environment is an explicit allowlist, with git pointed at an empty config" \
  "$(grep -c 'shell_environment_policy.include_only=\["HOME"' "$T/cdir.args"):$(grep -c 'shell_environment_policy.set={ GIT_CONFIG_GLOBAL = ".*/gitconfig", GIT_CONFIG_NOSYSTEM = "1", TMPDIR = ' "$T/cdir.args")" 1:1
need git clone -q --shared "$T/app" "$T/sharedclone" 2>/dev/null; cd "$T/sharedclone"; git remote set-url origin "$T/dash-wallet.git"; g checkout -q feat
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "a --shared clone: its alternates and theirs are granted, recursively" "$?:$(grep -c 'sharedclone/.git/objects" = "read"' "$T/cdir.args"):$(grep -c 'app/.git/objects" = "read"' "$T/cdir.args")" 0:1:1
cd "$T/app"
FAKE_FEAT_STUBBORN=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "a capability outside the sandbox that stays on (apps, browser, computer use) → not reviewed (exit 2)" "$?:$(V)" 2:none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "apps, browser and computer use, web search and lifecycle hooks are switched off for the review" "$?:$(grep -c -e '^features.apps=false$' -e '^features.computer_use=false$' -e '^web_search="disabled"$' -e '^features.hooks=false$' "$T/cdir.args")" 0:4
FAKE_MCP="canaryfs,second" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "the user's MCP servers are switched off by name for the review" "$?:$(grep -c '^mcp_servers={ "canaryfs" = { command = "/bin/sh", enabled = false }, "second" = { command = "/bin/sh", enabled = false } }$' "$T/cdir.args")" 0:1
FAKE_MCP="docs|http,loc" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … an http server gets an entry of its own transport (a stdio one next to its url fails codex's config load)" "$?:$(grep -c '"docs" = { url = "http://127.0.0.1:9/", enabled = false }' "$T/cdir.args")" 0:1
FAKE_MCP="stubborn" FAKE_MCP_STUBBORN=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … one that stays enabled → not reviewed (exit 2), no verdict" "$?:$(V)" 2:none
FAKE_MCP_RC=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … codex mcp list fails (exit 1, even with a list printed) → not reviewed (exit 2)" "$?:$(V)" 2:none
for bad in '{not json' '{"name": "fs", "enabled": true}' '[{"enabled": true}]' '[{"name": "fs", "enabled": null}]' '[{"name": " ", "enabled": true}]' '[{"name": "a\tb", "enabled": true}]' '[{"name": "a\nb", "enabled": true}]' '[{"name": "a\rb", "enabled": true}]'; do
  rm -f "$T/cdir.mcpfirst"; FAKE_MCP_FIRST="$bad" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
  ok "  … a first roster that does not parse ($bad), the read-back empty → not reviewed (exit 2)" "$?:$(V)" 2:none
done
rm -f "$T/cdir.mcpfirst"; FAKE_MCP_FIRST='[]' FAKE_MCP_RB_RC=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … the first listing fine, the read-back fails (exit 1, an empty roster printed) → not reviewed (exit 2)" "$?:$(V)" 2:none
rm -f "$T/cdir.mcpfirst"; FAKE_MCP_FIRST='[]' FAKE_MCP_RB='[{"name": "fs", "enabled": null}]' FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … a read-back entry whose enabled state is unknown (null) counts as on → not reviewed (exit 2)" "$?:$(V)" 2:none
for bad in '{}' '""' '[{"name": "fs"}]' '[{"name": " \t", "enabled": true, "transport": {"type": " "}}]'; do
  rm -f "$T/cdir.mcpfirst"; FAKE_MCP_FIRST='[]' FAKE_MCP_RB="$bad" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
  ok "  … a read-back that does not parse as a roster ($bad) → not reviewed (exit 2)" "$?:$(V)" 2:none
done
FAKE_FEAT_RC=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … codex features list fails (exit 1, every row printed as off) → not reviewed (exit 2)" "$?:$(V)" 2:none
FAKE_VERSION_RC=1 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "codex --version fails (exit 1, a version still printed) → not reviewed (exit 2)" "$?:$(V)" 2:none
DUP=""; for k in 1 2 3 4 5 6 7; do DUP+="apps stable false\\n"; done
FAKE_FEAT_ROWS="$DUP" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … seven copies of one capability, the others missing → not reviewed (exit 2)" "$?:$(V)" 2:none
ALL=""; for n in apps browser_use browser_use_external browser_use_full_cdp_access computer_use in_app_browser hooks; do ALL+="$n stable false\\n"; done
FAKE_FEAT_ROWS="${ALL}apps stable false\\n" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … all seven off but one listed twice → not reviewed (exit 2)" "$?:$(V)" 2:none
FAKE_FEAT_ROWS="$ALL" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … each of the seven exactly once and off → reviewed" "$?:$(V)" 0:clean
FAKE_MCP="docs.internal|http,npm:@scope/seq.thinking" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … names with . : @ / (accepted by codex) are switched off too, both transports" "$?:$(grep -c -e '"docs.internal" = { url = ' -e '"npm:@scope/seq.thinking" = { command = ' "$T/cdir.args")" 0:1
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "exec ignores the user's execpolicy rules but keeps config.toml (a keyring login store); the codex home is an explicit deny" \
  "$(grep -c '^--ignore-rules$' "$T/cdir.args"):$(grep -c '^--ignore-user-config$' "$T/cdir.args"):$(grep -c "\"$CODEX_HOME\" = \"deny\"" "$T/cdir.args")" 1:0:1
CLONE=$(python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$(cat "$T/cdir")")
ok "MCP probes and exec run with their working directory inside the review clone (the same configuration context)" "$(cat "$T/cdir.mcpcwd"):$(cat "$T/cdir.execcwd")" "$CLONE:$CLONE"
ok "the model's scratch is the review's own folder, not the shared temp dirs" \
  "$(grep -c -e "\"$(dirname "$(cat "$T/cdir")")/tmp\" = \"write\"" "$T/cdir.args"):$(grep -c 'TMPDIR = ".*/tmp" }' "$T/cdir.args"):$(grep -c -e ':tmpdir' -e ':slash_tmp' "$T/cdir.args")" 1:1:0
FAKE_VERSION=0.100.0 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "an older codex (no permission profiles) → not reviewed (exit 2)" "$?:$(V)" 2:none
FAKE_VERSION=0.163.0 FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … 0.163.0 → reviewed" "$?" 0
FAKE_VERSION=" " FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … no version at all → not reviewed (exit 2)" "$?" 2
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
CODEX_API_KEY=k-leak-me-4471 FAKE_LAST=$'leaked: k-leak-me-4471\n{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" > "$T/rep.out" 2>&1
ok "a key that reaches the answer is redacted in the printed and in the kept report" "$(grep -l 'k-leak-me-4471' "$T/rep.out" "$XDG_CACHE_HOME/prereview/"*.md 2>/dev/null | wc -l | tr -d ' '):$(grep -c 'REDACTED CODEX_API_KEY' "$T/rep.out")" 0:1
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
H=$(git rev-parse HEAD); python3 -c 'import fcntl,sys,time; f=open(sys.argv[1],"a"); fcntl.flock(f,fcntl.LOCK_EX); time.sleep(300)' \
  "$XDG_CACHE_HOME/prereview/.$H.lock" & LIVE=$!; sleep 1
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "a review of the same commit already running → exit 2, nothing touched (the running one owns the record)" "$?:$(V)" 2:clean
kill -9 $LIVE; wait $LIVE 2>/dev/null
FAKE_LAST='{"blocking": 1, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "its holder was killed → the kernel released the lock, reviewed" "$?:$(V)" 1:blocking
# the lock lives as long as the review: hold it from inside a running review (a slow fake codex), then try another
printf '#!/usr/bin/env bash\n[[ "$1" == --version ]] && { echo codex-cli 0.163.0; exit 0; }\n[[ "$1" == login ]] && exit 0\n[[ " $* " == *" mcp list "* ]] && { echo "[]"; exit 0; }\n[[ " $* " == *" features list "* ]] && { for n in apps browser_use browser_use_external browser_use_full_cdp_access computer_use in_app_browser hooks; do echo "$n stable false"; done; exit 0; }\n%s\nwhile [[ $# -gt 0 ]]; do [[ "$1" == -C ]] && c=$2; [[ "$1" == -o ]] && { cat "$c/../tmp/check" > "$2"; echo "{\\"blocking\\": 0, \\"suggestion\\": 0, \\"nitpick\\": 0}" >> "$2"; shift; }; shift; done\n' "$STALL" > "$T/bin/codex.slow"
chmod +x "$T/bin/codex.slow"; mkdir -p "$T/slow"; cp "$T/bin/codex.slow" "$T/slow/codex"
stall_reset; PATH="$T/slow:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; await_ready "a review inside codex"
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "a second review while the first is inside codex → exit 2" "$?" 2
touch "$RELEASE"; wait $SLOW; ok "  … the first one finishes and publishes" "$(V)" clean
# Ctrl-C signals the whole foreground process group: run the review in a group of its own and signal that
stall_reset; set -m; PATH="$T/slow:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; set +m; await_ready "Ctrl-C inside codex"
kill -INT -- -$SLOW 2>/dev/null; wait $SLOW 2>/dev/null; sleep 1
ok "a review interrupted inside codex leaves no folder behind" "$(leftovers)" 0
ok "  … and no verdict (it was dropped when the review started)" "$(V)" none
stall_reset; PATH="$T/slow:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; await_ready "TERM inside codex"
kill -TERM $SLOW 2>/dev/null; wait $SLOW 2>/dev/null; sleep 1
ok "TERM to the script's own pid alone → the review stops too (no folder, no verdict)" "$(leftovers):$(V)" 0:none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … and a new review starts at once (the lock is free)" "$?" 0
# cancelled while a codex probe stalls (mcp list here): the probe must not keep the lock either
need mkdir -p "$T/slowmcp"; printf '#!/usr/bin/env bash\n[[ "$1" == mcp ]] && { %s; exit 0; }\nexec "%s/bin/codex" "$@"\n' "$STALL" "$T" > "$T/slowmcp/codex"; chmod +x "$T/slowmcp/codex"
stall_reset; PATH="$T/slowmcp:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; await_ready "a stalled codex probe"; kill -TERM $SLOW 2>/dev/null
if await_exit $SLOW "TERM during a stalled codex probe"; then   # a timeout is its FAIL; no replacement races the lock
  FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "TERM during a stalled codex probe → the review stops at once, the lock is free" "$?" 0
fi
# cancelled while still fetching the base: the fetch must not keep the lock either
REALGIT=$(command -v git); need mkdir -p "$T/slowgit"; printf '#!/usr/bin/env bash\n[[ " $* " == *" fetch "* ]] && { %s; }\nexec "%s" "$@"\n' "$STALL" "$REALGIT" > "$T/slowgit/git"; chmod +x "$T/slowgit/git"
stall_reset; PATH="$T/slowgit:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; await_ready "a stalled base fetch"; kill -TERM $SLOW 2>/dev/null
if await_exit $SLOW "TERM during a stalled base fetch"; then   # a timeout is its FAIL; no replacement races the lock
  FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "TERM during a stalled base fetch → the review stops at once, the lock is free" "$?" 0
fi
need mkdir -p "$T/timedout"; printf '#!/bin/sh\necho "waiting for network" >&2; exit 124\n' > "$T/timedout/timeout"; chmod +x "$T/timedout/timeout"
PATH="$T/timedout:$PATH" "$P" > "$T/timedout.out" 2>&1
ok "a review that times out → exit 2, no verdict, and the end of codex's log" "$?:$(V):$(grep -c 'waiting for network' "$T/timedout.out")" 2:none:1
# a timeout that cannot kill the process group (or none at all): what codex leaves behind must not hold the lock
need mkdir -p "$T/faketimeout"; printf '#!/bin/sh\nshift; exec "$@"\n' > "$T/faketimeout/timeout"; chmod +x "$T/faketimeout/timeout"
stall_reset; PATH="$T/faketimeout:$T/slow:$PATH" "$P" >/dev/null 2>&1 & SLOW=$!; await_ready "a review under a weak timeout"
kill -TERM $SLOW 2>/dev/null; wait $SLOW 2>/dev/null; sleep 1
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "  … same, with a timeout that does not kill the group: codex's leftover child holds no lock" "$?" 0
touch "$RELEASE"   # let the stalled leftovers of the cancellation cases exit
mkdir -p "$T/tmp dir"; echo keep > "$T/tmp"; ( cd "$T" && TMPDIR="$T/tmp dir" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1 ) </dev/null
cd "$T/app"; TMPDIR="$T/tmp dir" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "TMPDIR with a space: cleanup removes only its own files" "$(cat "$T/tmp" 2>/dev/null):$(ls -A "$T/tmp dir" | wc -l | tr -d ' ')" keep:0
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1   # back to clean for what follows
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "reviewed against master, required against release → stale" "$(PREREVIEW_BASE=origin/release V)" stale

# a commit on the base: cached clean only for that base
g checkout -q -B onbase origin/master; "$P" >/dev/null 2>&1
ok "commit on the base → clean for that base" "$(V)" clean
ok "  … stale for a base it is not on" "$(PREREVIEW_BASE=origin/release V)" stale
# the base advances to a commit of the branch (its first commit landed): the same tip now has another net diff
MASTER=$(git rev-parse origin/master); g checkout -q -b two origin/master
echo p > p; g add p; g commit -qm p; FIRST=$(git rev-parse HEAD); echo q > q; g add q; g commit -qm q
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "two-commit branch → clean" "$(V)" clean
git push -q origin "$FIRST:master"; ok "  … master advanced on origin (not fetched here) → stale: the check refreshes the base" "$(V)" stale
git push -q -f origin "$MASTER:master"; ok "  … master back → clean again" "$(V)" clean
# the base moves on without changing the merge base: what changed on it was never checked against this branch
( cd "$T/seed" && g checkout -q master && echo m2 > m2 && g add m2 && g commit -qm m2 && git push -q origin master ) 2>/dev/null
ok "origin/master moved independently (same merge base) → stale" "$(V)" stale
git push -q -f origin "$MASTER:master"; ok "  … master back → clean again" "$(V)" clean
# the base moves while the review runs (another --status fetched it): the fresh verdict is stale, which is not a pass
FAKE_DURING="git -C '$T/app' push -q origin '$FIRST:master' && git -C '$T/app' fetch -q origin" \
  FAKE_LAST='{"blocking": 1, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "the base moved during a blocking review → exit 1, not 0" "$?:$(V)" 1:stale
git push -q -f origin "$MASTER:master"; git fetch -q origin
# the base moves on origin only (nothing here fetches it) while a clean review runs: the pass is read against the base
# as origin has it now, as the push gate reads it, so the run does not report 0 for a range the gate would refuse
# (moved in origin's repository itself: a push from this clone would update its origin/master as a side effect)
FAKE_DURING="git -C '$T/dash-wallet.git' update-ref refs/heads/master '$FIRST'" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "the base moved on origin during a clean review → exit 1, not 0" "$?" 1
git push -q -f origin "$MASTER:master"; git fetch -q origin
# and when that last fetch fails, there is no pass to report
need mkdir -p "$T/failgit"; printf '#!/usr/bin/env bash\nif [[ " $* " == *" fetch "* ]]; then n=$(cat "%s/ffetches" 2>/dev/null || echo 0); echo $((n+1)) > "%s/ffetches"; [[ "$n" -ge 1 ]] && exit 1; fi\nexec "%s" "$@"\n' "$T" "$T" "$(command -v git)" > "$T/failgit/git"; chmod +x "$T/failgit/git"
rm -f "$T/ffetches"; PATH="$T/failgit:$PATH" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "  … the fetch before the verdict read fails → exit 1, not 0" "$?" 1
# the same for a commit already on the base: its record is written, then the base moves before the review returns
need mkdir -p "$T/movegit"; printf '#!/usr/bin/env bash\n"%s" "$@"; rc=$?\n[[ " $* " == *" rev-parse --verify -q "*"^{commit}"* && ! -e "%s/moved" ]] && { touch "%s/moved"; "%s" -C "%s/dash-wallet.git" update-ref refs/heads/master "%s"; }\nexit $rc\n' "$(command -v git)" "$T" "$T" "$(command -v git)" "$T" "$FIRST" > "$T/movegit/git"; chmod +x "$T/movegit/git"
g checkout -q --detach origin/master; PATH="$T/movegit:$PATH" "$P" >/dev/null 2>&1
ok "a commit on the base, the base moves on origin right after its record is written → exit 1, not 0" "$?" 1
git -C "$T/dash-wallet.git" update-ref refs/heads/master "$MASTER"; git fetch -q origin; g checkout -q two
# the review clone must carry the base as origin has it, not this checkout's stale local master
g checkout -q -b drift origin/master; echo d2 > d2; g add d2; g commit -qm d2; git push -q origin "$FIRST:master"
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "origin's master moved, local master stale → the review clone's origin/master is the fresh tip" "$?:$(cat "$T/cdir.base")" "0:$FIRST"
git push -q -f origin "$MASTER:master"
g checkout -q -b fresh origin/master; echo z > z; g add z; g commit -qm z
"$P" --status >/dev/null 2>&1; ok "--status of an unreviewed HEAD → exit 0" "$?" 0
# a single-branch clone has no origin/master: the refresh must create it (a fetch into the tracking ref, not FETCH_HEAD)
need git clone -q --single-branch -b release "$T/dash-wallet.git" "$T/single" 2>/dev/null; cd "$T/single"
echo s > s; g add s; g commit -qm s
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1; ok "single-branch clone without origin/master → the base is fetched, reviewed" "$?:$(V)" 0:clean
cd "$T/app"
g checkout -q feat

# the git pre-push hook (a copy under .git/hooks)
git push -q origin other 2>/dev/null; ok "no gate → git push passes" "$?" 0
git config core.hooksPath "$T/sharedhooks"; "$P" --install >/dev/null 2>&1; ok "a shared hooks folder (core.hooksPath) → install refuses (exit 2), nothing written there" "$?:$([[ -e "$T/sharedhooks/pre-push" ]] && echo written || echo nothing)" 2:nothing
need mkdir -p "$T/sharedhooks"; printf '#!/bin/sh\n# installed by .claude/skills/pre-review/prereview.sh --install\n' > "$T/sharedhooks/pre-push"
"$P" --uninstall >/dev/null 2>&1; ok "  … and uninstall refuses too, another clone's shared gate stays" "$?:$([[ -e "$T/sharedhooks/pre-push" ]] && echo stays || echo gone)" 2:stays
git config --unset core.hooksPath
"$P" --install >/dev/null 2>&1; ok "install" "$?" 0
grep -q 'prereview.sh --install' .git/hooks/pre-push; ok "  … the hook is a marked copy, not a symlink" "$?$([[ -L .git/hooks/pre-push ]] && echo L)" 0
git push -q origin feat 2>/dev/null; ok "clean feat → pushed" "$?" 0
g checkout -q -b other2 origin/master; echo e > e; g add e; g commit -qm e
s=$(date +%s); FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' git push -q origin other2 2>/dev/null
ok "unreviewed, non-interactive → refused, no review run" "$?:$(V)" 1:none
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' tty git push -q origin other2 > "$T/tty.log" 2>&1
ok "unreviewed, from a terminal → the hook reviews it, clean → pushed" "$?:$(V)" 0:clean
g checkout -q -b other3 origin/master; echo f > f; g add f; g commit -qm f
FAKE_LAST='{"blocking": 2, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
git push -q origin other3 2>/dev/null; ok "blocking → refused" "$?" 1
git push -q origin --delete feat 2>/dev/null; ok "deletion → allowed" "$?" 0
# origin unreachable: a deletion to another dash-wallet remote needs no base and must pass; an update must not
need mkdir -p "$T/alt"; need git init -q --bare "$T/alt/dash-wallet.git"; git remote add alt "$T/alt/dash-wallet.git"
git push -q alt other3:refs/heads/doomed 2>/dev/null   # other3 is reviewed (blocking) → refused; put the branch there without the hook
git push -q --no-verify alt other3:refs/heads/doomed 2>/dev/null
mv "$T/dash-wallet.git" "$T/dash-wallet.git.off"
git push -q alt --delete doomed 2>/dev/null; ok "origin down: deletion-only push to another remote → allowed (no fetch needed)" "$?" 0
git push -q alt other3:refs/heads/x 2>/dev/null; ok "origin down: a push with code → refused (the range cannot be checked)" "$?" 1
mv "$T/dash-wallet.git.off" "$T/dash-wallet.git"
g checkout -q -b other4 origin/master; echo h > h; g add h; g commit -qm h; g checkout -q other3
FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' tty git push -q origin other4 > "$T/tty2.log" 2>&1
ok "terminal push of a branch that is not checked out → reviewed (in its own worktree), pushed" "$?:$(g checkout -q other4; V; g checkout -q other3)" 0:clean
ok "  … and git inside that worktree saw the pushed commit, not the checkout" "$(cat "$T/cdir.head")" "$(git rev-parse other4)"
g checkout -q other4; g tag -a v-test -m "annotated"; g checkout -q other3
git push -q origin v-test 2>/dev/null; ok "an annotated tag on a reviewed commit → pushed" "$?" 0
rm -rf "${XDG_CACHE_HOME:?}/pastaclaw"; mkdir -p "$T/bin2"; printf '#!/bin/sh\nfor a; do [ "$p" = -o ] && { echo partial > "$a"; exit 28; }; p=$a; done\n' > "$T/bin2/curl"; chmod +x "$T/bin2/curl"
g checkout -q other4; PATH="$T/bin2:$PATH" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "prompts cannot be fetched → not reviewed (exit 2), no verdict" "$?:$(V)" 2:none
ok "  … and a cut-off download leaves nothing in the cache" "$(ls -A "$XDG_CACHE_HOME/pastaclaw/"* 2>/dev/null | wc -l | tr -d ' ')" 0
need mkdir -p "$XDG_CACHE_HOME/pastaclaw/$PCSHA"; for f in review-agent verifier-agent security-auditor review project; do echo "# $f" > "$XDG_CACHE_HOME/pastaclaw/$PCSHA/$f.md"; done   # seeded again: the cases below must not reach the network
# a reviewed commit carrying its own hooks, and a user config that points core.hooksPath at a relative folder: nothing may run
g checkout -q -b hooky origin/master; need mkdir -p .githooks; printf '#!/bin/sh\ntouch "%s/HOOK_RAN"\n' "$T" > .githooks/post-checkout; chmod +x .githooks/post-checkout; g add .githooks; g commit -qm hooky
printf '[core]\n\thooksPath = .githooks\n' > "$T/hookcfg"
GIT_CONFIG_GLOBAL="$T/hookcfg" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "the reviewed commit's own hooks do not run while its tree is checked out (relative core.hooksPath)" "$?:$([[ -e "$T/HOOK_RAN" ]] && echo RAN || echo quiet)" 0:quiet
# a smudge filter in the user's git config, selected by the reviewed commit's .gitattributes: it must not run either
g checkout -q -b filtery origin/master; echo '* filter=evil' > .gitattributes; echo payload > f.txt; g add .gitattributes f.txt; g commit -qm filtery
printf '[filter "evil"]\n\tsmudge = touch %s/FILTER_RAN; cat\n' "$T" > "$T/filtercfg"
GIT_CONFIG_GLOBAL="$T/filtercfg" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "a smudge filter from the user's git config does not run on the review's checkout" "$?:$([[ -e "$T/FILTER_RAN" ]] && echo RAN || echo quiet)" 0:quiet
# a TMPDIR whose path holds a double quote and a backslash: the profile and the env set stay valid TOML, one entry each
need mkdir -p "$T/q\"d\\ir😀"; g checkout -q other4; TMPDIR="$T/q\"d\\ir😀" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
ok "paths with a quote, a backslash and a non-BMP character are valid TOML in the profile and the env set" "$?:$(python3 -c '
import sys
try: import tomllib
except ImportError: print("2 True"); sys.exit()   # tomllib is 3.11+; on an older python3 this check is skipped
args = open(sys.argv[1]).read().split("\n")
fs = [a for a in args if a.startswith("permissions.prereview.filesystem=")][0].split("=", 1)[1]
st = [a for a in args if a.startswith("shell_environment_policy.set=")][0].split("=", 1)[1]
t = tomllib.loads("x = " + fs); u = tomllib.loads("x = " + st)
print(sum(1 for k in t["x"] if "q\"d\\ir😀" in k), "q\"d\\ir😀" in u["x"]["TMPDIR"])' "$T/cdir.args" 2>&1)" "0:2 True"
g checkout -q feat
need mkdir -p "$T/nopy"; ln -sf "$(command -v dirname)" "$T/nopy/dirname"   # all the script needs before its python3 check
env -i HOME="$HOME" PATH="$T/nopy" "$(command -v bash)" "$P" --status > "$T/nopy.log" 2>&1; ok "no python3 on PATH → a clear message, exit 2" "$?:$(grep -c 'python3 is required' "$T/nopy.log")" "2:1"
g checkout -q other4
g checkout -q other3
PREREVIEW_BASE=origin/release git push -q origin feat:refs/heads/feat2 2>/dev/null; ok "reviewed against master, PREREVIEW_BASE=release → refused (stale)" "$?" 1
# two refs in one push: the first is accepted against the base as fetched, then the second's automatic review fetches a
# base that moved meanwhile — the first must be checked again (a git wrapper advances origin's master on the 2nd fetch)
g checkout -q -b other5 origin/master; echo i > i; g add i; g commit -qm i; g checkout -q feat
need mkdir -p "$T/racegit"; printf '#!/usr/bin/env bash\nif [[ " $* " == *" fetch "* ]]; then n=$(cat "%s/fetches" 2>/dev/null || echo 0); echo $((n+1)) > "%s/fetches"; [[ "$n" == 1 ]] && "%s" -C "%s/dash-wallet.git" update-ref refs/heads/master "%s"; fi\nexec "%s" "$@"\n' "$T" "$T" "$REALGIT" "$T" "$FIRST" "$REALGIT" > "$T/racegit/git"; chmod +x "$T/racegit/git"
# the hook is called directly with git's ref lines: git puts its own exec path first in PATH for hooks, so a wrapper
# named git on PATH never reaches a hook started by `git push`
HOOK=$(git rev-parse --path-format=absolute --git-path hooks)/pre-push; Z=0000000000000000000000000000000000000000
printf 'refs/heads/feat %s refs/heads/feat-race %s\nrefs/heads/other5 %s refs/heads/other5 %s\n' "$(git rev-parse feat)" "$Z" "$(git rev-parse other5)" "$Z" > "$T/race.refs"
PATH="$T/racegit:$PATH" FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' tty bash -c "'$HOOK' origin '$T/dash-wallet.git' < '$T/race.refs'" > "$T/race.log" 2>&1
# the refusal is read from the hook's own output: util-linux script(1) does not always hand the child's exit status on
ok "the base moved during the push's own review → the earlier ref is rechecked, push refused" "$(grep -c 'the base moved while this push' "$T/race.log"):$(cat "$T/fetches" 2>/dev/null)" 1:4   # fetches: up front, the review's, its verdict read's, the final check's
g checkout -q other5; ok "  … the later ref itself was reviewed against the moved base" "$(V)" clean; g checkout -q feat
# two unreviewed refs, cancelled during the first's review: the hook stops, the second is never started
g checkout -q -b c1 origin/master; echo c1 > c1; g add c1; g commit -qm c1; g checkout -q -b c2 origin/master; echo c2 > c2; g add c2; g commit -qm c2; g checkout -q feat
printf 'refs/heads/c1 %s refs/heads/c1 %s\nrefs/heads/c2 %s refs/heads/c2 %s\n' "$(git rev-parse c1)" "$Z" "$(git rev-parse c2)" "$Z" > "$T/cancel.refs"
stall_reset; PATH="$T/slow:$PATH" tty bash -c "'$HOOK' origin '$T/dash-wallet.git' < '$T/cancel.refs'" > "$T/cancel.log" 2>&1 & HK=$!
await_ready "the hook's first review"; pkill -TERM -f "$(printf '%s' "$HOOK origin" | sed 's/[][\\.*^$+?(){}|]/\\&/g')" 2>/dev/null; wait $HK 2>/dev/null; sleep 1; touch "$RELEASE"
g checkout -q c2; ok "cancelled during the first ref's review → the hook stops, the second ref is never reviewed" "$(V):$(grep -c 'cancelled: not pushing' "$T/cancel.log")" none:1; g checkout -q feat
git -C "$T/dash-wallet.git" update-ref refs/heads/master "$MASTER"; FAKE_LAST='{"blocking": 0, "suggestion": 0, "nitpick": 0}' "$P" >/dev/null 2>&1
cp "$P" "$T/moved.sh"; "$P" --uninstall >/dev/null 2>&1; "$T/moved.sh" --install >/dev/null 2>&1; mv "$T/moved.sh" "$T/gone.sh"
git push -q origin other3 2>/dev/null; ok "the installed script's source is gone → still gated" "$?" 1
echo '#!/bin/sh' > .git/hooks/pre-push; "$P" --install >/dev/null 2>&1; ok "someone else's pre-push hook → install refuses (exit 2)" "$?" 2
grep -q 'prereview' .git/hooks/pre-push; ok "  … and leaves it alone" "$?" 1
echo '#!/bin/sh' > .git/hooks/pre-push.keep; mv .git/hooks/pre-push.keep .git/hooks/pre-push; "$P" --uninstall >/dev/null 2>&1
ok "uninstall leaves a foreign hook" "$(head -1 .git/hooks/pre-push)" '#!/bin/sh'
rm -f .git/hooks/pre-push
if unwritable .git/hooks; then
  "$P" --install >/dev/null 2>&1; ok "unwritable hooks folder → install fails (exit 2)" "$?" 2
  chmod u+w .git/hooks; "$P" --install >/dev/null 2>&1; ok "  … writable again → installed" "$?" 0
  chmod a-w .git/hooks; "$P" --uninstall >/dev/null 2>&1; ok "unremovable hook → uninstall fails (exit 2)" "$?" 2; chmod u+w .git/hooks
else echo "skip unwritable-hooks cases: chmod does not block writes here (root?)"; "$P" --install >/dev/null 2>&1; fi
echo "fails: $FAILS"; [[ -n "${KEEP:-}" ]] && echo "kept: $T"; exit $FAILS
