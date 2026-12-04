#!/usr/bin/env bash
# Tests for hooks/approve-repl-heredoc.sh: bash tests/approve-hook-tests.sh
set -u
H="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/hooks/approve-repl-heredoc.sh"
fails=0
check() { # name expected(allow|none) command
  local got=none
  if jq -n --arg c "$3" '{tool_input: {command: $c}}' | "$H" | grep -q '"allow"'; then got=allow; fi
  if [[ "$got" == "$2" ]]; then echo "ok   $1"; else echo "FAIL $1: got $got"; fails=$((fails + 1)); fi
}
check ok1 allow $'/Users/viktorskalinins/IdeaProjects/my/call_me_maybe/.agents/skills/scala-repl/scala_repl_add continue --require refs -- <<\'EOF\'\nxs.filter(l => { val n = l.split(":")(1).toInt; n > 0 })\nEOF'
check ok2 allow $'scala_repl_add init --generation ab-12 --publish refs:Vector[String] -- <<\'SCALA\'\nval refs = 1\nSCALA\n'
check okSess allow $'SCALA_REPL_SESSION=w1 scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF'
check after none $'scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF\nrm -rf /tmp/x'
check early none $'scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF\nrm x\nEOF'
check unquoted none $'scala_repl_add continue --require a -- <<EOF\n$(rm x)\nEOF'
check pipe none $'scala_repl_add continue --require a -- <<\'EOF\' | sh\n1\nEOF'
check chain allow $'cd /tmp && scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF'
check sub none $'scala_repl_add continue --require $(rm x) -- <<\'EOF\'\n1\nEOF'
check other none $'grep -rn foo .\nbar'
check dq none $'scala_repl_add continue --require a -- <<"EOF"\n1\nEOF'
check okQuoted allow $'scala_repl_add init --publish \'refs:Vector[String]:all refs\' -- <<\'EOF\'\nval refs = Vector("a")\nEOF'
check badQuote none $'scala_repl_add init --publish \'a\'$(rm x)\'\' -- <<\'EOF\'\n1\nEOF'
check semi none $'scala_repl_add init --publish a;rm -- <<\'EOF\'\n1\nEOF'
check semiCd none $'cd /tmp; scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF'
check rootEnv allow $'SCALA_REPL_ROOT=/abs/root SCALA_REPL_SESSION=w1 scala_repl_add continue --require a -- <<\'SCALA\'\nx.map { s => s"$s" }\nSCALA'
check cdSub none $'cd $(rm x) && scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF'
check twoCd none $'cd /a && cd /b && scala_repl_add continue --require a -- <<\'EOF\'\n1\nEOF'
echo "$fails failed"
[[ $fails -eq 0 ]]
