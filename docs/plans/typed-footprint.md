# Plan: typed, answer-shaped queries to cut worker cost and context

Status: measured 2026-12-04/05, see `docs/benchmark/typed-footprint-results.md`. Recon: parent-direct typed queries ~$0.006/run (-80%). Long edits: one session per task + compaction at ~88K + tool rules in the system prompt, $0.26 vs $0.73 (round 12).

## Evidence (43 recon runs, p4 + pw)

- Cost split of a typical worker run (recon-T2-11): output 50% (thinking 18K of 34K output tokens), cache writes 30%, reads 20%.
  Worker prompt starts at 5.4K tokens and grows ~2.5K per request to ~60K: the growth is tool output.
- Workers bypass the REPL in about half the runs: 558 grep/cat/sed calls (2.2M chars) and 217 Read calls on .scala (0.49M chars)
  vs 603 REPL evals (1.5M chars). Both styles cost about the same ($0.035): the REPL as used is not cheaper than grep.
- Cost does not follow REPL error rate (errors ~3% of evals). It follows requests x context size and thinking.

## Hypotheses

- **H1 answer-shaped SemanticDB queries.** One typed function per code-navigation family (the same families as the
  scala-semantic MCP tools: members, enum cases, fields, callers with enclosing method, call path, reference counts by
  module and main/test, test files referencing symbols, subtypes). Resolution from SemanticDB symbols, not text; a name
  that resolves to several symbols returns the candidates in one line. Expected: one eval per question (or one eval for
  several), fewer requests, less thinking.
- **H2 compact typed output.** Results are case classes whose printed form is one short line (`path:line in Owner.method`),
  no source text unless asked, a "+N more: <exact next call>" footer instead of long dumps. Expected: smaller tool results,
  so smaller cache writes and reads per later request.
- **H3 steer to the typed path.** In the worker, grep/rg/cat/sed/Read on .scala are refused with a message that names the
  typed query for the question. Expected: removes the 50% bypass, so H1/H2 apply in every run.
- **H4 less thinking.** Worker reasoning effort low. With answer-shaped queries there is less to plan. Expected: output
  tokens down by a third.
- **H5 help diet.** `help` prints a short family index first; details on `help("topic")`. Expected: smaller first results.

## Test

Recon set A (current questions) and set B (other modules, held out from the design of H1), Haiku parent and worker,
3 reps per arm and set:
- base: skill snapshot `~/.skill-backups/scala-repl-pre-typed-20261204`, no worker steering, default effort;
- Q: new skill (H1+H2+H5);
- QS: Q + H3;
- QSE: QS + H4.

Metrics: cost, worker requests, output and thinking tokens, cache-write tokens, max worker prompt, bypass calls, score.
Acceptance: an arm with cost at most base - 25% and mean score not lower than base - 0.5/8, on both sets.
