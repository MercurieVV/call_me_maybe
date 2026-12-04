# Typed footprint: results (base vs Q vs QS vs QSE)

Run 2026-12-04, `scripts/bench-run.scala typed`. Plan: [`docs/plans/typed-footprint.md`](../plans/typed-footprint.md). Haiku parent and worker, recon
sets A (`recon-8de661c.json`) and B (`recon-B-8de661c.json`, other modules), 3 reps per arm and set, one run at a time.
Work dir `.../scratchpad/bench/typed3/<arm>`. Ledger after: spent: $7.3464 of $8.60.

Arms: base = skill snapshot `~/.skill-backups/scala-repl-pre-typed-20261204`; Q = typed queries (`queries.scala`) + compact output +
short `help` (H1, H2, H5); QS = Q + worker refused grep/cat/Read on .scala (H3); QSE = QS + worker `effort: low` (H4).

## Means

| arm | set | n | cost | worker req | out K tok | cache write K | cache read K | max worker prompt K | bypass calls | query evals / evals | score | missed per run |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|---|
| base | A | 3 | $0.0307 | 17.7 | 23.6 | 63.2 | 585 | 64.8 | 19.7 | 0/3 | 7/8 | Q7 ; Q7 ; Q7 |
| base | B | 3 | $0.0278 | 20.3 | 22.3 | 49.7 | 580 | 52.2 | 7.3 | 0/40 | 7.67/8 | Q7 ; - ; - |
| Q | A | 3 | $0.0151 | 12 | 11.1 | 22 | 132 | 23.7 | 0 | 20/31 | 7/8 | Q5 ; Q5 ; Q5 |
| Q | B | 3 | $0.0124 | 10.3 | 9.3 | 17.5 | 98 | 20 | 0.7 | 20/25 | 8/8 | - ; - ; - |
| QS | A | 3 | $0.0140 | 10 | 11.2 | 19.1 | 103 | 21.6 | 0.3 | 22/25 | 7/8 | Q5 ; Q5 ; Q5 |
| QS | B | 3 | $0.0145 | 11 | 11.3 | 21.3 | 119 | 23.7 | 0.7 | 24/28 | 8/8 | - ; - ; - |
| QSE | A | 3 | $0.0122 | 8 | 8.9 | 17.3 | 76 | 19 | 1.7 | 16/19 | 7/8 | Q5 ; Q5 ; Q5 |
| QSE | B | 3 | $0.0124 | 8.7 | 8.3 | 18 | 92 | 20.5 | 0 | 14/22 | 8/8 | - ; - ; - |

## Per hypothesis

- **H1+H2+H5 (base -> Q): cost -51% on A, -55% on B, score equal** (A 7/8 both, B 8 vs 7.67). Every cost component falls:
  worker requests 18-20 -> 10-12, output tokens 23K -> 9-11K, cache writes 50-63K -> 18-22K, cache reads 580K -> 100-130K, peak worker
  context 52-65K -> 20-24K. Workers used the queries in 65-80% of evals and stopped bypassing to grep/cat without being told (bypass 7-20 -> ~0).
  Holds on B, the held-out set.
- **H3 steering (Q -> QS): no effect.** Q already removed the bypass; QS A -7%, B +17% (noise).
- **H4 effort low (QS -> QSE): small.** A -13%, B -14%; output tokens -10-25%. Within run-to-run spread at n=3.
- Acceptance (cost <= base -25%, score >= base -0.5): met by Q, QS and QSE on both sets. Simplest arm that meets it: Q.

## What the score difference is made of

- base misses Q7 (Span# type refs vs companion calls, per module main/test) in 4 of 6 runs; `refCounts` answers it directly. Caveat: the
  design brief asked for type-vs-term ref counts, a family taken from the recon questions, so this gain is partly fitted.
- Q/QS/QSE miss A's Q5 (WsHost.make -> Marks.add chain) in every run. The chain passes through data (UiEvent -> Command -> match), not a
  static reference path; `callPath` finds none and the worker stops there, where base reads the source and follows it. A gap to close:
  callPath could fall back to "callers of the target, then callers of those" with the enclosing methods, or report the data hand-off.

## Earlier batch (score files lost)

A first parallel batch (same arms, run dir names collided across arms, so 10 of 24 failed at prepare; its scratch dir was later wiped)
gave consistent valid runs: base B $0.0243, $0.0205; Q A $0.0126, Q B $0.0123, $0.0136 (+1 invalid, no evals); QS B $0.0354, $0.0127,
$0.0118; QSE A $0.0162, $0.0234, QSE B $0.0161, $0.0151, $0.0151. Not in the means above.

## Anomalies and fixes

- Parallel arms with one `--work` dir collide (run ids lack the arm). Use one work dir per arm.
- Each run left a Mill daemon in its repo copy (10 found, load average ~150). `PrepareCommand` now runs `mill --no-daemon`; the sequential
  batch left none.
- base runs are flagged valid=false by the old engagement rule when the worker never uses the REPL; they are counted here as base behaviour.

## Round 2: callPath follows data hand-offs (2026-12-04)

`callPath` now also follows SemanticDB synthetics (implicit/given/apply), override dispatch, and data hand-offs (a case class or enum
case built in one method, matched or read in another), tried in that order, widest last. Root cause of the Q5 miss: the WsHost.make ->
Marks.add chain has no call edge at all (UiEvent.RangeMarked built in make, read in Interpreter.primitive, which builds Command.Mark,
matched in CanvasOps.transition). Tests: QueryTests 39/39. Arm Q, one run at a time, work dir `.../scratchpad/bench/typed4`.
A2 = same modules, other symbols (its Q5 is the Marks.remove sibling), held out from the callPath design. Ledger after: spent: $7.5457 of $8.60.

| arm | set | costs | mean | score per run |
|---|---|---|---:|---|
| Q | A | 0.0160, 0.0099, 0.0128 | 0.0129 | 8, 8, 8 |
| Q | A2 | 0.0109, 0.0124, 0.0145 | 0.0126 | 8, 8, 8 |
| Q | B | 0.0116, 0.0142, 0.0113 | 0.0124 | 8, 8, 8 |
| base | A2 | 0.0262, 0.0177, 0.0420 | 0.0286 | 7, 6, 7 |

- Q now scores 8/8 in all 9 runs (round 1: 7/8 on A, Q5 missed every time); cost unchanged (A $0.0151 -> $0.0129).
- Held-out A2: Q -56% cost and +1.3 questions vs base. Peak worker context 15-24K vs base 46-75K.
- Caveat: when several equally short hand-off chains exist, callPath prefers the one whose read is nearest the next hop's line: a heuristic.

## Round 3: queries.scala on Analyzer (2026-12-04)

queries.scala now calls `Analyzer` (scalasemantic-analysis 0.9.1, same version as core; `lazy val analyzer` in repl-init.scala) for definition
locations and reference sites (`findUsages`), name candidates (`findSymbol`), direct subtypes (`classHierarchy.knownSubtypes`) and constructor
parameters (`methodOrTermSignature`). Output on the graph-explorer copy: 575 lines over 66 queries, identical to the pre-change file except one
ambiguity line whose kind word for `Command.Mark` was hash-order dependent (object) and is now deterministic (case). Kept: enclosing-definition
frames (Analyzer.outline spans are next-sibling based and misattribute refs after a nested val: tried, 228 lines differed), the call graph and
hand-off tiers (Analyzer.callPath is method-only and finds no path for WsHost.make -> Marks.add; proposal in docs/plans/upstream-callpath-handoff.md),
supertypes (parentWalk drops Object, labels library parents), members (Analyzer.members has no signatures). 595 -> 600 lines.

### Round 3 benchmark: Analyzer-backed queries (2026-12-04)

Arm Q, one run at a time, work dir `.../scratchpad/bench/typed5`. Ledger after: $7.6643 of $8.60.

| set | costs | mean (round 2) | scores |
|---|---|---:|---|
| A | 0.0125, 0.0109, 0.0121 | 0.0118 (0.0129) | 0*, 8, 8 |
| A2 | 0.0121, 0.0130, 0.0092 | 0.0114 (0.0126) | 8, 8, 8 |
| B | 0.0145, 0.0128, 0.0214 | 0.0162 (0.0124) | 8, 8, 8 |

- *A rep 1: the parent ran the worker in the background, returned a placeholder, then answered in the task-notification turn with bare
  JSON, no fenced block (format fail). Re-scored with the block added (copy in scratchpad `rescore-A1`): 7/8, Q5 missed (the parent
  reported the two hand-off hops as uncertain and gave other lines).
- B rep 3 is the outlier (14 requests, 6 Read calls, 40K cache write); the other 8 runs are $0.009-0.015.
- Verdict: no regression from moving onto Analyzer; cost and score are within round 2's spread.

## Round 4: no worker (D) and preloaded query index (QI) (2026-12-04)

D: the Haiku parent calls scala_repl_add itself (no subagent), prompt carries the query index (`query-index.txt`, 14 lines) and says
the session is running. QI: worker as in Q, index in the agent definition, told to skip status/help. One run at a time, work dir
`.../scratchpad/bench/typed6`. Ledger after: $7.8071 (+ one QI rerun) of $8.60.

| arm | set | costs | mean | scores | parent evals | wall s |
|---|---|---|---:|---|---|---|
| D | A | 0.0053, 0.0070, 0.0054 | 0.0059 | 8, 8, 8 | 1-2 | 23-144 |
| D | A2 | 0.0055, 0.0054, 0.0056 | 0.0055 | 8, 8, 8 | 2 | 25 |
| D | B | 0.0072, 0.0065, 0.0071 | 0.0069 | 8, 8, 8 | 3-4 | 32-36 |
| QI | A | 0.0101, 0.0102, (0.0108*) | 0.0104 | 8, 8, 8* | 0 | 50 |
| QI | A2 | 0.0093, 0.0138, 0.0084 | 0.0105 | 8, 8, 8 | 0 | 43-79 |
| QI | B | 0.0140, 0.0110, 0.0104 | 0.0118 | 8, 8, 8 | 0 | 54-70 |

- D: -53% vs Q (round 2/3 mean ~$0.013), 9/9 runs 8/8, wall about half. The parent answers all 8 questions in 1-4 evaluations
  (4.5-13K chars of query output in its context, peak context 21-26K tokens).
- QI: -15% vs Q; workers make 4-10 requests instead of 6-14.
- *QI A rep 1 failed on an API network error (no cost) and was rerun as rep 4. QI A rep 2 gave bare JSON without the fence (same parent
  format failure as round 3); re-scored with the fence: 8/8.
- Caveat for production: with a Sonnet/Opus parent, D puts the query output (here ~2-3K tokens per question set) into the expensive
  context, while delegation puts the worker's hand-back there (~2K tokens) plus the worker's own cost. D wins when the questions map onto
  typed queries; delegation remains for open-ended searches.

## Round 5: compact hand-back + `.json` (QJ) and `.json` for the direct parent (DJ) (2026-12-04)

QJ = QI + worker returns answers with path:line and "code: eval #n" (no pasted code; the bridge records each evaluation in
`.repl-session/<stem>.evals/<n>.scala`) + `.json` on query results. DJ = D + the `.json` line. One run at a time, work dir
`.../scratchpad/bench/typed7`. Ledger after: $7.9649 of $8.60.

| arm | A | A2 | B | mean | previous arm | scores |
|---|---|---|---|---:|---|---|
| DJ | 0.0054, 0.0064, 0.0050 | 0.0048, 0.0058, 0.0049 | 0.0094, 0.0067, 0.0080 | 0.0063 | D 0.0061 | 9 x 8/8 |
| QJ | 0.0103, 0.0093, 0.0101 | 0.0097, 0.0086, 0.0090 | 0.0124, 0.0105, 0.0113 | 0.0101 | QI 0.0109 | 9 x 8/8 |

- QJ: -7% vs QI, within run-to-run spread; worker requests 4-7. Parent peak context unchanged (22-24K): with 8 short answers the
  hand-back was already small, so dropping the code matters only when workers run long chains.
- DJ: no change vs D (B slightly higher: more query output read, 7-13K chars). `.json` does not shorten what Haiku reads or writes here.
- No format failures in these 18 runs (2 of 18 in rounds 3-4), too few to credit `.json`.
- Verdict: 3+4 are neutral on cost at this task size; keep them for precision (machine-readable rows, code by reference) and for longer
  worker sessions, where pasted code and prose grow the parent context.
