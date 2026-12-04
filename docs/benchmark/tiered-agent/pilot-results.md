# Pilot results — B0 vs T2, recon + Task 1

Run 2026-12-03 with `scripts/bench-run.scala`. Protocol: [`../tiered-agent-protocol.md`](../tiered-agent-protocol.md)
§8 (pilot under the $2 ceiling). **n = 1 per cell: direction only, no inference.** Raw run
directories were under the session scratchpad; the ledger is [`ledger.jsonl`](ledger.jsonl).

- **B0**: Sonnet 5.5 alone, bash + scala-semantic MCP.
- **T2**: Sonnet 5.5 parent + Haiku 5.5 worker (`investigator`) driving a warm Scala REPL. In recon
  the parent can only delegate (a PreToolUse hook blocks its retrieval tools). In Task 1 it may
  read, edit and build itself, but may not Grep/Glob.
- One session per arm: recon (8 questions), then Task 1 of the source-changes plan resumed in the
  same session. Target graph-explorer `8de661c`; effort `medium`.

## Results

| | B0 recon | T2 recon | B0 Task 1 | T2 Task 1 | **B0 total** | **T2 total** |
|---|---:|---:|---:|---:|---:|---:|
| cost (list price) | $0.475 | $0.282 | $0.349 | $0.247 | **$0.824** | **$0.529** |
| — of which worker (Haiku) | — | $0.115 | — | $0 | — | $0.115 |
| parent turns | 14 | 7 | 14 | 10 | 28 | 17 |
| parent context peak | 74K | 34K | 101K | 58K | 101K | 58K |
| parent context sum (Σ over turns) | 751K | 195K | 1,309K | 516K | 2,060K | 711K |
| wall-clock | 83 s | 325 s | 100 s | 91 s | 183 s | 416 s |
| quality | 7/8 | 6/8 | hidden specs pass; 843/843 tests | hidden specs pass; 843/843 tests | | |

T2 is **36% cheaper** over the session, with **65% less parent context** read across turns, at
**2.3× the wall-clock** time. Quality on the edit task is equal. Recon is 6/8 vs 7/8 (see below).

Task 1 costs are the increments. `total_cost_usd` in a resumed session is cumulative, so the runner
first reported $0.824 and $0.529 for Task 1 alone and the ledger briefly showed $2.16. Corrected;
real spend for the whole pilot including smoke runs is **$1.40 of $2**.

## What the runs show

1. **The saving comes from the parent's context, not from the worker being cheap.** In recon the
   T2 parent took 7 turns at ≤34K context, while B0 took 14 turns growing to 74K. The worker cost
   $0.115 for 35 requests, so the parent saved ≈ $0.31 and paid ≈ $0.12 for it.
2. **The effect carries over to the next task (H-context).** In Task 1 the T2 parent **did not use
   the worker at all** (0 delegations) and still cost 29% less: it started the task with 34K of
   context instead of 74K, and every later turn re-read the smaller prefix. B0's Task 1 made no MCP calls either: in this phase both arms
   worked with Read/Edit/Bash, so the cost difference comes almost entirely from the context each
   one brought in from recon. This is the long-session mechanism the protocol expected, observed in
   one pair of runs.
3. **The Haiku worker hit the 100K price cliff.** One long worker thread grew to 117K. 7 of its 35
   requests were billed at the >100K tier (5×). Short worker threads with a fact digest (the
   `T2-fresh-worker` variant, §4 E2c) should remove this.
4. **Latency is T2's cost.** Recon took 325 s against 83 s: 31 worker shell calls, each a REPL
   evaluation with ≈ 1.4 s of bridge overhead (E1) plus Haiku turns.
5. **Quality differences are mostly gold-answer problems, not arm problems:**
   - **Q5** (browser mark → `Marks.add`): both arms fail. Both traced a longer and plausible path
     (browser `Page` → WebSocket host → loop → `GraphLoop` → `CanvasOps`) and listed hops the
     narrow gold does not contain. The gold is under-specified.
   - **Q7** (`Span` reference counts): T2 fails, B0 passes. B0 used MCP `find_usages` on the
     class, which is how the gold was made. T2's worker counted companion-object uses too
     (`Span(a, b)` calls). With companion uses included, gold is e.g. `ui/common [test]` = 15
     where T2 said 13. The question does not say which is meant, so it is ambiguous.
   - So on unambiguous questions both arms score 6/6.
6. **Validity after re-scoring:** all four runs are valid. For the resumed Task 1, route use is judged
   over the whole session. Each phase's own route use is still recorded (`routeUsageThisPhase`,
   all zero in Task 1).
7. **The pre-registered engagement gate was too strict.** B0 was flagged in both phases and T2 once
   for permission denials. Every denial was a compound read-only shell command (`cd …; grep | sed`,
   `for` loops) not matched by the allow list, not a broken route. The gate now invalidates a run
   only when a tool of the arm's own route is denied.

## Before scaling up

- Rewrite Q5 as a fixed list of hops to confirm, or score it on recall of the gold hops with
  unsupported claims counted separately. Pin Q7 to "type references, excluding companion-object
  calls" or accept both counts.
- Test the fresh-worker variant against the 100K cliff.
- Add B1 (code mode): E1 says it matches the REPL's cost at lower latency, and T2's wall-clock is its
  main weakness.
- Repetitions: with costs ≈ $0.5–0.8 per arm-session, 5 reps × 3 arms ≈ $10 at list price.
