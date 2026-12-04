# Scala REPL setup for Codex and Claude Code

Use the [Scala REPL skill](../.agents/skills/scala-repl/SKILL.md) for filesystem work, data gathering, and deterministic automation. Compose each chain in Scala and use shell tool calls to invoke `scala_repl_add`. For a tool without a Scala API, invoke it through `os.proc` from Scala. Keep reusable automation in Scala CLI programs.

## Install the launcher and skill

1. Make `scala-cli` available on PATH in both harnesses.
2. Install the full `.agents/skills/scala-repl` directory under both `~/.codex/skills/scala-repl` and `~/.claude/skills/scala-repl`. Keep its scripts and resources alongside `SKILL.md`.
3. Put an executable `scala_repl_add` launcher on PATH. This workstation uses `~/.local/bin/scala_repl_add` as a symlink to `~/.codex/skills/scala-repl/scala_repl_add`.
4. Add the following policy to `~/.codex/AGENTS.md` and `~/.claude/CLAUDE.md`, merging it into any existing scripting instructions.

   > Use the Scala REPL skill and `scala_repl_add` for local reads, searches, data processing, and deterministic automation. Use shell tools only for standalone `scala_repl_add` calls. Put orchestration and filesystem operations in Scala, and invoke required external tools from Scala. Write reusable scripts as Scala CLI programs.

## Register the shell guard for all agents

The existing workstation guard is a Scala CLI program at `~/.codex/hooks/scala-repl-guard.sc` and `~/.claude/hooks/scala-repl-guard.sc`. Use the same guard implementation in both locations and keep the review and trust steps in [the shell guard notes](user-stories/delegated-data-gathering.md#optional-shell-guard).

- **Codex** — In `~/.codex/hooks.json`, use a global `PreToolUse` command hook with the matcher `^(Bash|bash|exec_command|shell_command|shell|local_shell|functions\.exec_command)$`. Set its command to `/opt/homebrew/bin/scala-cli run -q --suppress-outdated-dependency-warning ~/.codex/hooks/scala-repl-guard.sc -- --mode codex`. Use the absolute paths for the local installation and review the hook in `/hooks`.
- **Claude Code** — In `~/.claude/settings.json`, use a global `PreToolUse` command hook with the matcher `Bash`. Set its command to `/opt/homebrew/bin/scala-cli run -q --suppress-outdated-dependency-warning ~/.claude/hooks/scala-repl-guard.sc -- --mode claude`. Use the absolute paths for the local installation. If the existing entry calls `scala-repl-guard-hook.sh` and that wrapper filters for `scala-repl-investigator`, replace that entry with the direct Scala command so parent sessions are covered too.

Preserve other settings and hook entries when editing either configuration.

## Verify in both harnesses

From a fresh Codex session and a fresh Claude Code session, each outside this repository, create an empty REPL with `scala_repl_add new-session smoke-test`. If that name is taken, choose another. Use the same session name for all follow-up calls. A fresh named REPL also preserves existing sessions if the default bridge returns only a PID and rejects `init`.

Use the generation returned by the active session:

```sh
SCALA_REPL_SESSION=smoke-test scala_repl_add init --generation GENERATION --publish smokeValue -- 'val smokeValue = 40'
SCALA_REPL_SESSION=smoke-test scala_repl_add continue --generation GENERATION --require smokeValue -- 'println(smokeValue + 2)'
```

Verify that the second call prints `42` and that a direct `pwd` shell tool call is denied with guidance to use the REPL. Repeat the denial check in a parent session and in a `scala-repl-investigator` session to cover both paths.
