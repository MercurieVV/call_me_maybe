#!/usr/bin/env bash
# Claude Code PreToolUse(Bash) hook: approve a scala_repl_add init/continue call whose code is a quoted heredoc.
#
# Why: Claude Code's shell checks read the heredoc body as shell and deny Scala such as
#   xs.filter(l => { val n = l.split(":")(1).toInt; n > 0 })
# ("Contains brace with quote character (expansion obfuscation)"), even when scala_repl_add is allowed. A quoted
# heredoc (<<'EOF') is never expanded by the shell, so the body is data for the REPL, not shell.
#
# Approves only this exact shape, anything else gets no decision (the normal permission flow):
#   [path/]scala_repl_add init|continue [--generation T] [--require N]... [--publish N]... -- <<'DELIM'
#   ...Scala...
#   DELIM
# with nothing after the closing delimiter, no other line equal to it, option values of [A-Za-z0-9_.:,/[]-] or '...',
# and optional prefixes: one `cd <path> && `, SCALA_REPL_ROOT=<path>, SCALA_REPL_SESSION=<name>. Approving it grants no more than an allow rule for scala_repl_add
# would: the REPL itself can run arbitrary code. Deny rules still apply.
#
# Install (.claude/settings.json):
#   {"hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command",
#     "command": "<skill dir>/hooks/approve-repl-heredoc.sh"}]}]}}
set -u
command -v jq >/dev/null 2>&1 || exit 0
cmd="$(jq -r '.tool_input.command // empty' 2>/dev/null)" || exit 0
[[ "$cmd" == *$'\n'* ]] || exit 0

first="${cmd%%$'\n'*}"
body="${cmd#*$'\n'}"
# trailing newlines and trailing blanks on the last line do not matter
while [[ "$body" == *$'\n' ]]; do body="${body%$'\n'}"; done

sq="'"
val="([][A-Za-z0-9_.:,/-]+|${sq}[^${sq}]*${sq})"
path='[A-Za-z0-9_./~-]+'
re="^(cd $path && )?((SCALA_REPL_ROOT|SCALA_REPL_SESSION)=$path )*([A-Za-z0-9_./~-]*/)?scala_repl_add (init|continue)( --(generation|require|publish) $val)* -- <<'([A-Za-z_][A-Za-z0-9_]*)'[[:space:]]*$"
[[ "$first" =~ $re ]] || exit 0
dre="<<'([A-Za-z_][A-Za-z0-9_]*)'[[:space:]]*$"
[[ "$first" =~ $dre ]] || exit 0
delim="${BASH_REMATCH[1]}"

last="${body##*$'\n'}"
[[ "$body" == *$'\n'* ]] || last="$body"
last="${last%"${last##*[![:space:]]}"}"
[[ "$last" == "$delim" ]] || exit 0
# the delimiter must close the heredoc only once: an earlier line equal to it would end the heredoc early
n=0
while IFS= read -r line; do
  line="${line%"${line##*[![:space:]]}"}"
  [[ "$line" == "$delim" ]] && n=$((n + 1))
done <<< "$body"
[[ $n -eq 1 ]] || exit 0

printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow","permissionDecisionReason":"scala_repl_add with a quoted heredoc: the body is REPL code, not shell"}}'
