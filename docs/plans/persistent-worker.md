# Plan: persistent worker, explicit resets, saved knowledge

Status: phases 0-4 done 2026-12-04. Phase 4 result: acceptance not met (H +43% cost vs F on A2/B, quality level; P over the 100K tier and worse), see
`docs/benchmark/persistent-worker-results.md`. Ledger $6.67 of $7.30. Follows `docs/benchmark/repl-describe-results.md` (why describe gave no big difference: workers
rebuild the same chains every run, and cost follows worker requests).

## Goal

The main agent keeps one worker and one REPL for its whole session and resets them only on purpose. What a worker learns
(working chains, facts with locations) is saved to disk, so a reset, a REPL restart or a new session starts from it, not
from zero.

## Today

| layer | lifetime | gap |
|---|---|---|
| parent context | one conversation | – |
| worker (investigator) | one parent session if re-used via SendMessage (policy in CLAUDE.md and `delegated-data-gathering.md`) | context grows without bound; nothing survives the thread |
| REPL JVM, bindings | until stop or crash | a new agent does not know what is bound; a restart loses it all |
| `repl-init.scala`, skill | disk | agents never write to it |

## Design

1. **Keep by default.** One worker per parent session and project root, one REPL per root. Parent re-uses both.
2. **Explicit reset, three kinds**, decided by the parent: worker only, REPL only, both. Triggers:
   - worker prompt near 100K tokens (Haiku bills 5× above it): reset the worker;
   - topic change (another module or question family): reset the worker, keep the REPL;
   - code edited: reindex and drop stale notes; no worker reset needed;
   - REPL broken or bindings stale: reset the REPL.
3. **Handoff before every worker reset.** The worker saves what is worth keeping (below) and returns a 5-10 line digest:
   saved helper names, the notes it added, open questions. The new worker gets the digest in its first prompt.
4. **Saved knowledge, two files** under the session directory `.repl-session/` (private, not committed):
   - `helpers.scala`: named functions that worked. Loaded after `repl-init.scala` on every REPL start; listed by `help`.
   - `notes.jsonl`: short facts with `path:line` refs, each stamped with the sha of the files it cites. A note whose
     file changed is shown as stale (and dropped on `notes(prune = true)`).

## API

```scala
saveHelper(name: String, purpose: String)   // persist the session's own definition of name (source kept by the bridge)
helpers(): String                           // one line each: signature  // purpose
dropHelper(name: String): String
note(text: String, refs: String*)           // refs as "path:line"; file shas recorded
notes(filter: String = "", prune: Boolean = false): String   // valid first, stale marked
```

`saveHelper` takes the source from the evaluation that defined `name` (the bridge keeps each successful evaluation's code),
not from the model, so what is saved is what compiled. The bridge loads `helpers.scala` one definition at a time, skips and
reports a definition that no longer compiles, and never fails startup on it.

## Phases

**Phase 0: probes. Done 2026-12-04 ($0.008).**
- Claude Code `claude -p`: SendMessage (a deferred tool, loaded via ToolSearch) resumes a finished subagent with its context:
  the worker answered a code word given in its first turn. The reply arrives asynchronously; `-p` runs a second turn for it
  and emits a second `result` event (the bench parser must take the last one; `total_cost_usd` is cumulative).
- Prompt size: every subagent hand-back the parent sees ends with `<usage>subagent_tokens: N …</usage>`, so the parent can
  apply the 100K trigger itself.
- dsh: `dsh-tool-subagent` with `backgroundMode: continuable` starts a durable child; `send_message` (from
  `dsh-tool-subagent-control`) sends follow-ups, a cold child resumes. Used in the installed presets; the `scala` profile's
  setting is to check when wiring the dsh arm.

Original probe list:
- In `claude -p`, does SendMessage to a finished subagent resume it with its context? (probe with Haiku, < $0.02)
- Can the parent see a worker's prompt size? Agent tool result usage fields; else the worker reports its last prompt size
  from `status` or counts requests.
- dsh: does a `subagent` thread persist between calls? If not, only the file layer applies there.

**Phase 1: helpers file. Done.** Bridge keeps the source of each successful evaluation by defined name; `saveHelper` / `helpers` /
`dropHelper`; load on start with per-definition skip; `scala_repl_add help` lists them. Tests: `tests/KnowledgeTests.scala`.

**Phase 2: notes. Done.** `note` / `notes` with sha stamps, staleness and prune. Same test file.

**Phase 3: rules. Done.** Worker rules in `investigator.md` and the three adapters (`.claude/agents`, `.codex/agents`,
`.github/agents`); parent rules (keep by default, reset table, handoff message) in `docs/user-stories/delegated-data-gathering.md`;
one line each in `SKILL.md` and `repl-api.txt`. Not added: a CLAUDE.md snippet (the routing rule in the user story carries one sentence).

### Decisions (phases 1-2)

- **Plumbing: a file the bridge writes and the REPL reads.** Evaluation sources are known to the bridge; `saveHelper` runs in the
  REPL JVM. Rather than a request channel back to the bridge (extra op, REPL-to-socket client, timing), the bridge records the
  top-level definitions of each evaluation in `<root>/.repl-session/<stem>.defs.scala` (same file format as helpers) and passes
  its path, the state directory and the load-report path to the REPL as env vars (`SCALA_REPL_DEFS_FILE`,
  `SCALA_REPL_STATE_DIR`, `SCALA_REPL_HELPER_REPORT`). `saveHelper` / `helpers` / `dropHelper` / `note` / `notes` are plain REPL
  functions over files (`knowledge.scala`, `notes.scala`, shared with the bridge and the tests). No new socket op; the bridge
  stays the only writer of the definitions record and of the load report.
- **Same-evaluation save.** The record is written before the evaluation runs and put back if it fails, so
  `def f ...; saveHelper("f", ...)` in one evaluation works and a definition from a failed evaluation is never saved. What is
  saved is source that compiled, not model text.
- **Scope: per root, not per session.** `helpers.scala` and `notes.jsonl` sit in `.repl-session/` and are shared by all named
  sessions of the root (a helper is a fact about the project). The definitions record and the load report are per session.
- **What counts as a definition.** Column-0 `def`, `val`, `lazy val`, `object`, `class`, `trait`, `enum`, `type` and named `given`,
  with the evaluation's import lines in front and companions joined. Not saved: `var`, patterns, extensions, anonymous givens,
  plain statements.
- **Load.** After repl-init, one `:load` per helper, in saved order. A failure (first compiler message line kept) is skipped and
  reported in `status` (`helpers.loaded/skipped`), the bridge log, the `helpers()` listing (`[SKIPPED at start: ...]`). If the REPL
  dies on one, it is restarted and every helper is reported as not loaded. Helpers also reload when the bridge restarts the REPL
  after a crash or timeout.
- **Notes.** `notes.jsonl`: id (6 hex of text+refs, re-adding the same note replaces it), time, text, refs `{path, loc, sha256}`
  with root-relative paths; refs to missing files or outside the root are refused. `notes()` lists valid first, then `STALE`
  with the changed or missing file; `prune = true` deletes all stale notes whatever the filter. An unparsable line is kept and counted.
- Writes to `helpers.scala` / `notes.jsonl` are atomic (temp file + move).

### Limits

- A helper may use only repl-init API, its own arguments and earlier saved helpers; one that reads a session binding compiles in
  the session but is skipped at the next start. Saved order matters for helpers that call each other.
- `dropHelper` does not undefine a name in the running REPL; it is gone at the next start.
- The definition parser is line-based (column-0 heads, indented bodies); a triple-quoted string with column-0 text inside a def
  would cut it. Helpers that start slowly (a `val` that scans the repo) run at every REPL start; keep them to `def`.
- Staleness is per file (sha), not per line: any edit to a cited file stales its notes.
- `.repl-session/` is git-ignored here; in another project add it to `.gitignore` if the notes are private.
- `stop` returns before the bridge process has removed its socket; a `start` issued at once can reach the closing server (seen
  in the tests, which wait for `status` to fail). Not changed here.

**Phase 4: measure.** One session = a chain of three phases: recon A (current questions) → recon B (new questions, same repo,
other modules) → recon A' (A's question families on other symbols). Arms:
- **F**: fresh worker and fresh REPL per phase (today's benchmark);
- **P**: one worker and REPL for the chain, no files;
- **H**: like P, plus helpers/notes and a forced handoff + worker reset between phases.

Haiku parent and worker, 3 reps per arm (9 sessions, about $0.12 each, ≈ $1.10). Metrics: cost and worker requests per
phase, failed evals, helpers reused, recon score. Expected: F flat across phases; P and H cheaper in A' than in A; H keeps
the gain after its reset. Run as A -> A2 -> B (sets in `docs/benchmark/tiered-agent/recon-A2-8de661c.json`, `recon-B-8de661c.json`), runner
`scripts/bench-run.scala chain|report`; cost $1.21; ceiling raised to $7.30; ledger $6.67. Results: `docs/benchmark/persistent-worker-results.md`.

## Acceptance

- A helper saved in one session is callable after a REPL restart and in a new agent session, and `help` shows it.
- Stale notes are marked after the cited file changes.
- Phase 4: H's cost on A' at most F's minus 20%, quality unchanged. Otherwise report the gap and why.

## Risks

- Helpers overfit to one question; keep them small and generic (`refsByModule`, `callPath`), and list them with a purpose.
- A wrong note misleads every later worker: notes carry refs, and refs are checked against current file shas.
- Saved helpers are code that runs at REPL start: the file sits in the private `.repl-session/` directory, written only by the
  bridge.
