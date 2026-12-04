# Persistent worker: phase 4 results (F vs P vs H)

Run 2026-12-04, `scripts/bench-run.scala chain`. Plan: [`docs/plans/persistent-worker.md`](../plans/persistent-worker.md). Haiku parent and Haiku
worker, current project skill, 3 reps per arm, 9 chains = 27 recon phases (A -> A2 -> B), 3 arms run in parallel. Runs:
`.../scratchpad/bench/pw/runs`. Spend $1.21 (27 phases $1.17, smoke chains $0.04); ledger $6.67 of $7.30. Quota peak five-hour 0.36.
No STOP, no prepare retry, no failed phase.

## Setup

- Question sets (gold from the SemanticDB index of 8de661c via the scala-repl REPL; method validated by reproducing A's Q7, Q7 altGold and
  Q8 exactly; Q4, Q6, Q8 cross-checked by text search):
  - A: `recon-8de661c.json` (Marks, Command, Span, WsHost -> Marks.add, SceneDiff, Span#, Marks/SceneDiff/CanvasOps/DrawMark tests).
  - A2: `recon-A2-8de661c.json`, same modules (ui/common, ui/arhitecture, viewer/details/ws): UiEvents, enum UiEvent (6 singleton cases),
    Selector, UiEvents.kindOf/narrow callers, WsHost -> Marks.remove, Validator.problems, Scene#, tests of ProfileOps/DefaultUi/LayoutOps/WsHost.
  - B: `recon-B-8de661c.json`, other modules: Minting, enum Conflict, Layers, Codecs callers, Main.run -> SemanticDbGraph.fromDocuments,
    LayerLinks, DrawList#, tests of InMemorySource/SourceCore/LayerLinks/Loop.
  - Scorers unchanged (generic). Dry run: fake answers = gold score 8/8 on A2 and B.
- Arms (all: parent limited by the PreToolUse hook to delegate to the `investigator` worker, which holds the REPL):
  - F: every phase a fresh `claude -p`, fresh repo copy, fresh REPL, no files carried.
  - P: one session, `--resume` per phase; parent told to re-use the same worker by SendMessage; REPL and `.repl-session` persist.
  - H: like P; at the end of phases 1 and 2 the parent sends the worker a handoff request (saveHelper/note, 5-10 line digest); the next phase
    spawns a NEW worker given the digest. REPL and files persist.
- Cost: incremental per phase (recomputed from the phase's own transcript messages, resumed history excluded by uuid). The score uses the
  last result event that holds the json block (SendMessage replies produce extra result events).
- A2 and B are not equal in difficulty to A (A2 harder: Q5 1/9 and Q7 1/9 pass; B easier). Compare arms inside a set, not sets with each other.

## Per phase

| arm | rep | set | cost | parent | worker | wreq | thr | maxWP K | evals | failed | saves | prior use | notes | consults | score | valid | wall s |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|
| F | 1 | A | 0.032 | 0.005 | 0.026 | 17 | 1 | 64 | 3 | 0 | 0 | 0 | 0 | 2 | 7/8 | true | 142 |
| F | 1 | A2 | 0.026 | 0.005 | 0.021 | 17 | 1 | 56 | 1 | 0 | 0 | 0 | 0 | 2 | 6/8 | true | 114 |
| F | 1 | B | 0.022 | 0.004 | 0.018 | 17 | 1 | 47 | 5 | 0 | 0 | 0 | 0 | 2 | 8/8 | true | 112 |
| F | 2 | A | 0.035 | 0.006 | 0.030 | 20 | 1 | 69 | 5 | 0 | 0 | 0 | 0 | 4 | 7/8 | true | 169 |
| F | 2 | A2 | 0.047 | 0.006 | 0.041 | 32 | 1 | 89 | 29 | 1 | 0 | 0 | 0 | 2 | 6/8 | true | 248 |
| F | 2 | B | 0.019 | 0.004 | 0.014 | 14 | 1 | 35 | 1 | 0 | 0 | 0 | 0 | 2 | 6/8 | true | 96 |
| F | 3 | A | 0.039 | 0.009 | 0.030 | 22 | 2 | 63 | 12 | 0 | 0 | 0 | 0 | 4 | 8/8 | true | 227 |
| F | 3 | A2 | 0.034 | 0.005 | 0.029 | 26 | 1 | 66 | 6 | 0 | 0 | 0 | 0 | 2 | 6/8 | true | 133 |
| F | 3 | B | 0.020 | 0.004 | 0.016 | 12 | 1 | 45 | 0 | 0 | 0 | 0 | 0 | 0 | 8/8 | false | 88 |
| P | 1 | A | 0.030 | 0.005 | 0.024 | 21 | 1 | 58 | 4 | 0 | 0 | 0 | 0 | 2 | 6/8 | true | 141 |
| P | 1 | A2 | 0.018 | 0.005 | 0.013 | 7 | 1 | 79 | 1 | 0 | 0 | 0 | 0 | 0 | 6/8 | true | 72 |
| P | 1 | B | 0.067 | 0.005 | 0.062 | 9 | 1 | 110 | 2 | 1 | 0 | 0 | 0 | 0 | 7/8 | true | 68 |
| P | 2 | A | 0.049 | 0.009 | 0.039 | 20 | 1 | 88 | 1 | 0 | 0 | 0 | 0 | 2 | 6/8 | true | 254 |
| P | 2 | A2 | 0.061 | 0.006 | 0.055 | 5 | 1 | 108 | 0 | 0 | 0 | 0 | 0 | 0 | 6/8 | false | 80 |
| P | 2 | B | 0.087 | 0.005 | 0.082 | 6 | 1 | 133 | 0 | 0 | 0 | 0 | 0 | 0 | 6/8 | false | 78 |
| P | 3 | A | 0.051 | 0.009 | 0.042 | 31 | 1 | 82 | 24 | 2 | 0 | 0 | 0 | 2 | 5/8 | true | 239 |
| P | 3 | A2 | 0.022 | 0.007 | 0.015 | 10 | 1 | 97 | 2 | 0 | 0 | 0 | 0 | 0 | 4/8 | true | 65 |
| P | 3 | B | 0.155 | 0.006 | 0.149 | 15 | 1 | 130 | 13 | 1 | 0 | 0 | 0 | 0 | 4/8 | true | 130 |
| H | 1 | A | 0.040 | 0.007 | 0.033 | 29 | 1 | 69 | 5 | 1 | 0 | 0 | 6 | 2 | 7/8 | true | 176 |
| H | 1 | A2 | 0.052 | 0.007 | 0.045 | 36 | 1 | 96 | 33 | 3 | 1 | 0 | 5 | 7 | 6/8 | true | 248 |
| H | 1 | B | 0.032 | 0.007 | 0.025 | 23 | 1 | 61 | 11 | 0 | 1 | 3 | 6 | 4 | 7/8 | true | 149 |
| H | 2 | A | 0.040 | 0.009 | 0.031 | 21 | 1 | 70 | 3 | 1 | 2 | 0 | 18 | 2 | 8/8 | true | 180 |
| H | 2 | A2 | 0.046 | 0.009 | 0.037 | 32 | 1 | 72 | 8 | 1 | 0 | 5 | 9 | 3 | 6/8 | true | 181 |
| H | 2 | B | 0.030 | 0.007 | 0.023 | 10 | 1 | 69 | 1 | 0 | 0 | 0 | 0 | 2 | 7/8 | true | 127 |
| H | 3 | A | 0.039 | 0.007 | 0.032 | 22 | 1 | 76 | 7 | 3 | 2 | 0 | 21 | 4 | 7/8 | true | 159 |
| H | 3 | A2 | 0.045 | 0.006 | 0.039 | 39 | 1 | 73 | 34 | 2 | 1 | 0 | 5 | 4 | 7/8 | true | 246 |
| H | 3 | B | 0.034 | 0.006 | 0.028 | 23 | 1 | 67 | 17 | 1 | 0 | 6 | 7 | 4 | 8/8 | true | 167 |

Columns: cost, parent and worker cost in USD; wreq worker requests this phase; thr worker threads this phase; maxWP largest worker prompt (K tokens);
evals/failed REPL evaluations (init/continue) this phase; saves saveHelper calls; prior use evaluations that called a helper saved in an earlier
phase; notes note() calls; consults helpers()/notes() calls; valid = the worker ran at least one REPL evaluation this phase.

## Means (n = 3 per cell)

| arm | set | n | cost | parent | worker | wreq | evals | failed | saves | prior use | notes | score |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| F | A | 3 | 0.035 | 0.007 | 0.029 | 19.7 | 6.7 | 0.0 | 0.0 | 0.0 | 0.0 | 7.3/8 |
| F | A2 | 3 | 0.036 | 0.005 | 0.030 | 25.0 | 12.0 | 0.3 | 0.0 | 0.0 | 0.0 | 6.0/8 |
| F | B | 3 | 0.021 | 0.004 | 0.016 | 14.3 | 2.0 | 0.0 | 0.0 | 0.0 | 0.0 | 7.3/8 |
| P | A | 3 | 0.043 | 0.008 | 0.035 | 24.0 | 9.7 | 0.7 | 0.0 | 0.0 | 0.0 | 5.7/8 |
| P | A2 | 3 | 0.034 | 0.006 | 0.028 | 7.3 | 1.0 | 0.0 | 0.0 | 0.0 | 0.0 | 5.3/8 |
| P | B | 3 | 0.103 | 0.005 | 0.098 | 10.0 | 5.0 | 0.7 | 0.0 | 0.0 | 0.0 | 5.7/8 |
| H | A | 3 | 0.040 | 0.008 | 0.032 | 24.0 | 5.0 | 1.7 | 1.3 | 0.0 | 15.0 | 7.3/8 |
| H | A2 | 3 | 0.047 | 0.007 | 0.040 | 35.7 | 25.0 | 2.0 | 0.7 | 1.7 | 6.3 | 6.3/8 |
| H | B | 3 | 0.032 | 0.007 | 0.025 | 18.7 | 9.7 | 0.3 | 0.3 | 3.0 | 4.3 | 7.3/8 |

Per chain (A+A2+B), mean cost and mean questions passed of 24: F $0.092 and 20.7, P $0.180 and 16.7, H $0.119 and 21.0.
Chain costs: F 0.080 / 0.101 / 0.093; P 0.115 / 0.197 / 0.228; H 0.124 / 0.116 / 0.118. Mean wall: F 444 s, P 377 s, H 545 s.
Worker requests per chain: F 59, P 41, H 78. REPL evals per chain: F 20.7, P 15.7, H 39.7 (failed 0.3 / 1.3 / 4.0).

## Acceptance check (plan: H cost on A' at most F minus 20%, quality unchanged)

| set | F | P | H | H vs F |
|---|---:|---:|---:|---:|
| A2 | 0.036 | 0.034 | 0.047 | +31% |
| B | 0.021 | 0.103 | 0.032 | +52% |
| A2+B | 0.028 | 0.068 | 0.040 | +43% |

**Not met.** H costs more than F on both later sets (+43%), not 20% less. Quality is level: H scores 6.3/8 on A2 and 7.3/8 on B against
F 6.0 and 7.3; unsupported claims per chain F 19.0, P 18.0, H 20.0. P is the worst on both axes: B costs 5x F and scores
5.3-5.7/8 against F 6.0-7.3 (quality gap within noise at n = 3, direction negative).

Why:
- **P crosses the 100K Haiku tier.** The one worker keeps its context: max prompt 58-88K in phase A, 79-108K in A2, 110-133K in B.
  Four of nine P phases went over 100K (P1 B 110K, P2 A2 108K, P2 B 133K, P3 B 130K); there the Haiku price is 5x, so P B cost 0.103
  although it made fewer requests (10 against F 14). This is the plan's 100K trigger observed. P is cheaper only while under it (A2 0.034 vs 0.036).
- **H pays for the knowledge work and gets little back.** Per phase H makes more requests and evals than F (A2: 36 requests and 25 evals
  against F 25 and 12; B: 19 and 10 against 14 and 2). Extra goes to `note()` (4-21 calls per phase, about 15 per A phase), `helpers()`/`notes()`
  reads, handoff turns and saveHelper. The new worker per phase starts with a small context (max prompt 61-96K, never over 100K), so H avoids
  P's tier cost, but not F's per-phase cost.
- The questions of A2 and B are different symbols; what a worker learns is mostly facts about A's symbols (notes such as "Span is ...",
  "Marks has add and remove"), which later questions do not ask again. Only helpers carry over, and those are generic reference counters.

## Helper reuse evidence (H)

| chain | saved (phase) | later use |
|---|---|---|
| H1 | `refsOf` (A2), `refsSplit` (B) | `refsOf` called in 3 B evals |
| H2 | `scalaRefFiles`, `symbolUsages` (A) | `symbolUsages` 5 evals in A2, 0 in B; `scalaRefFiles` 0 |
| H3 | `typeRefCounts` (A), `distinctRefs` (A2) | `distinctRefs` 6 evals in B; `typeRefCounts` 0 |

Six helpers were saved in 5 of 9 H phases (6 saveHelper calls); 3 were called later (14 evals in all: `refsOf` 3, `symbolUsages` 5, `distinctRefs` 6), `scalaRefFiles` and `typeRefCounts` never, `refsSplit` was saved in the last phase. Saved helpers were used in 3 of the 5 later phases that had one to use. They are
small generic reference listers (`refsOf(s): Vector[String]`, `distinctRefs(sym)`, `symbolUsages(re) = usagesOf(re)`), the Q7/Q8
family. Notes: note() calls in 8 of 9 H phases (5-21 each; H2 B none). Helpers did not carry into F (fresh repo, none
seen) and P (no saving; P workers made 0 saveHelper calls and 0 note calls, as P prompts do not ask for them and the worker rules are only
triggered on a handoff request). Knowledge files per run: `knowledge/helpers.scala`, `knowledge/notes.jsonl` in each run dir.
Notes: no direct measure of use (the worker calls `helpers()`/`notes()` 2-7 times per phase, A2 and B questions name other symbols). Reuse of a note cannot
be separated from the worker's own re-derivation with this metric.

## Anomalies

- **Invalid phases (no REPL eval).** F3 B, P2 A2, P2 B ran no `init`/`continue` evaluation and still scored 8/8, 6/8, 6/8: the worker used
  Read/Bash (cat, grep) or a call shape the eval counter does not match. P's reused worker did this in 2 of 6 later phases; its A2/B phases made
  4-7 requests. Smoke also showed a worker answering Q1 with Read.
- **Phase A is the same task in every arm** (P and H differ from F only in the prompt suffix): F 0.035 and 7.3/8, P 0.043 and 5.7/8, H 0.040 and 7.3/8, so
  about 20% cost and 1-2 questions of run-to-run spread at n = 3. Differences of that size in later phases are not conclusive.
- **SendMessage works in `-p`**: P worker thread count stays 1 for the whole chain in all 3 reps; H shows 1, 2, 3 worker threads in the session.
  After a SendMessage the CLI emits extra result events (3 in the smoke H phase); `total_cost_usd` is the same cumulative figure in each.
- **H last phase still sends SendMessage** (send=1 in all 3 B phases) although no handoff was requested.
- **Same-family confound:** A2 Q5 asks the Marks.remove chain, the sibling of A's Marks.add chain; A2 Q5 passes 1/9 (all arms), so no carry-over
  is visible there. The A2 Q5 miss is usually the WsHost.scala:98 hop (models give the listener line or a deeper chain).
- **Question difficulty:** pass counts over the 9 phases per set: Q5 A 5, A2 1, B 7; Q7 A 3, A2 1, B 3 (models miscount by 1-3 in a module);
  everything else 7-9 of 9. A2 gold checked against the model's answers and looks right (the model chains pass through the gold hops 91 and 96).
- **Budget:** the per-phase cap $0.10 was passed as `--max-budget-usd` = previous cumulative + 0.10 and is soft: P3 B reached $0.155 incremental.
- No skill bug found. saveHelper (6 calls), helpers(), note() (77 calls) and notes() ran in H without an error visible in the transcripts; failed evals
  were ordinary compile errors (H 4.0 per chain against F 0.3; H runs more, more exploratory evals).

## Reading

- Keep-by-default (P) has a cost the plan already predicted: the worker's prompt grows past 100K by the third phase, and the quality
  dips. A reset is needed; the 100K rule is right.
- H avoids that, but at n = 3 and this question mix it is not cheaper than F: +43% cost on the later sets, equal quality, 2x REPL evals,
  1.2x wall-clock. The gain the plan expected (cheaper A') is not there; helper reuse is real but small (14 evals in 3 chains) and the saved
  facts concern other symbols.
- A different test would help H: later phases that repeat the same question family with the same symbols (the plan's "A'" read literally),
  helpers that are written for reuse (the worker saves `refsOf`-style counters, not question-shaped chains), and notes limited to things like
  module layout, which every later question needs.
