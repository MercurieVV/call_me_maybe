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

## Round 6: MCP-direct (M) and Sonnet parent with D (2026-12-04)

M = Haiku parent with only the scala-semantic MCP tools (no REPL, no worker). D/sonnet = arm D with a Sonnet parent. One run at a time,
work dir `.../scratchpad/bench/typed8`. Stopped by the budget gate after 7 runs: ledger $8.3980 of $8.60.

| arm | set | costs | mean | scores | parent requests | tool calls | peak context |
|---|---|---|---:|---|---|---|---|
| M (Haiku, MCP) | A2 | 0.0233, 0.0286, 0.0316 | 0.0278 | 6, 6, 5 | 13-21 | 39-52 MCP | 64-86K |
| M (Haiku, MCP) | B | 0.0317 | 0.0317 | 7 | 21 | 66 MCP | 70K |
| D (Haiku, REPL) round 4 | A2 / B | | 0.0055 / 0.0069 | 8 x6 | 3-4 | 2-4 evals | 22-26K |
| D (Sonnet, REPL) | A2 | 0.1118, 0.1201, 0.0858 | 0.1059 | 8, 8, 8 | 3-4 | 2-3 evals | 20-28K |

- MCP-direct is ~5x the cost of D at a lower score (A2 5.7/8 vs 8/8): the parent makes 40-66 MCP calls, each answer a separate tool
  result, and its context grows to 64-86K. The typed queries win because one evaluation answers several questions, compactly.
- Sonnet parent with D: same 8/8, same 2-3 evaluations, ~19x the Haiku cost; nearly all of it is Sonnet's per-request price on a ~20K
  system prompt, not query output (4-19K chars). Not measured: Sonnet parent + Haiku worker (QJ), the remaining open comparison.

## Round 7: Markdown and build/test helpers (2026-12-04, built, not yet benchmarked)

Evidence from 34 dsh long-horizon runs: per run, mill build/test output 24 calls / 110K chars; Markdown read/grep 11.6 calls / 54K chars
(decisions.md tail/grep/read about 3x per run); the old `mdDocument/findHeader/mdExcerpt` helpers were used 2 times. Lesson of improvements.md:
docs do not change behaviour, the shortest listed path does. So the helpers are typed `Qr` rows, listed in `query-index.txt` (17 lines).

Code: `.agents/skills/scala-repl/mdbuild.scala` (pure parsers and rows, one process boundary), wrappers in `repl-init.scala`, tests
`tests/MdBuildTests.scala` (40 checks, fixtures `tests/fixtures/md` and `tests/fixtures/mill`: real Mill output of an ok run, one munit failure and
three compile errors, plus a scalatest sample). All suites pass: MdBuildTests 40/40, QueryTests 44/44, DescribeTests 110/110, KnowledgeTests 29/29,
approve-hook-tests 0 failed.

| function | output | graph-explorer 8de661c: size vs raw |
|---|---|---|
| `mdOutline(path, maxLevel = 3, show = 30)` | heading tree: `## title  L12-40  1.2K` (level, line range, chars), header with lines/chars/sections | ARCHITECTURE.md: 245 chars vs 11.6K file; decisions.md first 8 of 94: 794 chars vs 128.8K |
| `mdSection(path, heading or regex, show = 40, nested = false, width = 240)` | section body to the first nested heading; nested titles with ranges as a note; `path:from-to` header | "How a click becomes a change", 6 lines: 781 chars (full section 1.2K) |
| `mdRecent(path, n = 3, lines = 2, level = 0)` | last n sections of an append-only log, file order, first lines | last 3 of decisions.md with 1 line each: 798 chars (tail -n 40 is about 3-5K) |
| `mdFind(regex, pathPrefix, show = 30)` | `path:line in "Section title"  snippet`; hidden dirs skipped | "Mill" in decisions.md, 5 of 11: 917 chars |
| `mdLinksTo(file)` | which .md files link to a file, `path:line in "Section" [label]` (inline and reference links, resolved relative to the source) | 162 chars |
| `compile(module)` | `ui.common compile: ok (N warnings, 3s)` or errors `path:line: message`, deduplicated, "+N more" | ok 41 chars; 3 errors about 330 chars vs 1.1K raw |
| `test(module, only = "")` | `passed/failed/ignored (total, suites, s)` + failed tests `path:line  Suite.test: first assertion line` | ui.common.test: 80 chars ok, about 220 with one failure, vs 10.0K / 8.0K raw |
| `testsOf(module, names = false)` | suites with literal `test("...")` counts, no run (law suites flagged "generated"); run totals come from `test` | one line per suite |

Build runner: `mill --no-daemon` only, one job at a time (a second key answers "busy"), every call returns within `waitSec` (default 50, max 55):
"still running ... call again" means call the same function again, the job continues. The process timeout is 25 min; `cancelBuilds()` kills it.
The full log stays in `.repl-session/build-last.log`; each start appends a line to `.repl-session/mill-invocations.log` (the runner metric counts it).
Parsed: Mill's per-task prefix and ANSI colours are dropped; failure blocks are grouped per task id because parallel suites interleave; munit
(`==> X Suite.test 0.05s Exception: path:line`, context lines, first message line), scalatest (`*** FAILED ***` + `(File.scala:N)`), totals from
`Test run X finished: F failed, I ignored, T total` (passed = total - failed - ignored), Scala 3 and scalac/javac error layouts. A compile failure of the
test module is reported as errors, not as "no tests"; output that parses to nothing prints the last lines and the log path.
Verified on a real prepared copy of 8de661c: ui.common.test 164 tests (20 suites) pass; an edited assertion gives the `MarksSuite.scala:10` row; three injected
compile errors give three rows; `only = "graphx.ui.common.MarksSuite"` runs one suite; `waitSec = 1` returns "still running" and the second call collects it; an unknown module prints the Mill error line.
Caveat: `testsOf` is a static scan (ui.common: 106 literal calls, 164 run: law and Discipline suites generate tests), which the DOC question D7 is built to expose.

### Question set DOC (`recon-DOC-8de661c.json`, ids D1-D8)

5 Markdown (D1 decision entry by topic with heading and line; D2 the ## sections of ARCHITECTURE.md with lines; D3 the last three decisions;
D4 the user-story file with a "Decision of the owner" dated 2026-11-15; D5 every Markdown file mentioning 001-drill-down-through-layers.md, 17 files) and 3
build/test (D6 total and failed tests of ui.common.test: 164 / 0; D7 tests run by InstancesSuite, 22, a law suite with 4 literal tests, and its declaration line; D8 graph.common and
graph.common.test compile). Questions were written before the helpers' output on this target was looked at.
Gold: Markdown facts read straight from the files of a `git archive 8de661c` copy (`git show`, `grep -n '^## '`, `grep -rl`), build facts from real
`mill --no-daemon ui.common.test`, `graph.common.compile`, `graph.common.test.compile` runs in that copy (details in the file's `derivedWith`).
Scorers are generic and selected by the question's `kind`: `record` (every gold key must match; `path:line` values compare by path suffix and line; numbers/booleans
accept numeric/"true" strings), `records` (ordered array of records) and `pathset` (precision and recall >= 0.9, the former Q8 scorer); the answer format comes from the question's `hint`.
Offline check: `typed --arm D --set DOC --dry-run` and `--arm DM` both score 8/8 with fake gold (valid, 0 cost); a synthetic transcript checks the new metrics.

### Runner changes

- `typed --arm D|DM --set DOC`. D is now the baseline of this round: skill dir `~/.skill-backups/scala-repl-pre-mdbuild` (project skill as of before these helpers: old
  index of 15 lines, old repl-init); DM = the same direct arm with the current skill and its new index (the `.json` line kept). Backups: `~/.skill-backups/scala-repl-{codex,claude}-mdbuild-pre`.
- `Ceiling` 10.60 (+2.00 md/build). Ledger is not touched by dry runs.
- New metrics per run (`typed.mdBuild`, columns `eval chars`, `md chars`, `build chars`, `mill runs` in `typed-report`): total REPL evaluation output chars; evaluation
  output attributed per helper (`evalCharsByHelper`; an evaluation calling several helpers counts its whole output under each); md chars = output of evaluations that call md helpers +
  Bash/Read/Grep results that touch `.md`; build chars = output of evaluations that call compile/test/testsOf/build or `sh("mill", ...)` + Bash results of `mill`; mill runs = Bash
  `mill` calls + `mill-invocations.log` lines + `sh`/`build` evaluations naming mill.
- Not run: no paid run. Next: `typed --arm D --set DOC` x3 and `--arm DM --set DOC` x3 (Haiku, about $0.006 each for D on sets A/B), one run at a time.

### Round 7 benchmark: DOC set, D (old index) vs DM (md + build helpers) (2026-12-04)

Haiku parent, no worker, one run at a time, work dir `.../scratchpad/bench/typed9`. Ledger after: $8.4615 of $10.60.

| arm | costs | mean | scores | parent requests | eval output chars | missed |
|---|---|---:|---|---|---|---|
| D (old index) | 0.0186, 0.0120, 0.0113 | 0.0140 | 5, 5, 5 | 7-9 | 19-58K | D6, D7, D8 every run (build/test answers null) |
| DM (new index) | 0.0055, 0.0090, 0.0072 | 0.0072 | 7, 8, 7 | 3-4 | 12-32K | D7 twice (static testsOf count 4 instead of 22 run) |

- DM: -49% cost, +2.3 questions, half the requests, wall 31-44 s vs 52-125 s.
- The score gain is all build/test: D never got a test count or compile status from the old build()/sh path. Both arms answered the
  5 Markdown questions correctly in every run, so Markdown helpers change cost (fewer, smaller reads), not correctness, on this set.
- D7 (law-generated tests: 22 run, 4 literal) is the expected trap for `testsOf`; the one run that ran `test(only = ...)` got it.

## Round 8: editing task (task1), ED-old vs ED-new (2026-12-04)

Task1 of the graph-explorer plan (TextDiff + Marks.shift + suites), Haiku parent, no worker, hidden specs (3 mill test commands, now
`--no-daemon`). ED-old = old skill + Bash mill; ED-new = current skill + query index, Bash mill refused, verification via compile/test.
Work dir `.../scratchpad/bench/ed`. Ledger after: $8.5995 of $10.60.

| arm | costs | mean | hidden specs | parent requests | verifications | build output chars | wall s |
|---|---|---:|---|---|---|---|---|
| ED-old | 0.0223, 0.0234, 0.0227 | 0.0228 | 3/3 x3 | 17-19 | 9-11 Bash mill | 5.8-8.1K | 105-122 |
| ED-new | 0.0232, 0.0216, 0.0248 | 0.0232 | 3/3 x3 | 15-19 | 9-11 compile/test | 5.3-6.3K | 139-155 |

- No difference in cost or quality. The task is small (17-19 requests, peak context ~50K, 0 Markdown reads): build output is ~6K chars
  of ~50K context, so compacting it cannot move cost. Verification count is the same: the model verifies as often either way.
- ED-new is ~30 s slower: every compile/test call starts Mill without a daemon.
- ED-old left a Mill daemon per run (Bash `mill` from the agent); the runner killed it.
- The dsh long-horizon figures (139 turns, 24 mill calls / 110K chars, 12 Markdown reads per run) come from multi-task runs; a test of
  the build/Markdown helpers on editing needs a task of that size (plan tasks 1-3 chained), not task1 alone.

## Round 9: tasks 1-3 in one session, ED-old vs ED-new (2026-12-04): invalid, budget-limited

Cap $0.20 per run. Every run ended on the budget: five final messages say "I stopped ... because the budget ran out / is nearly spent"
(claude -p shows the model its remaining budget), the sixth ended with error_max_budget_usd. Costs ED-old 0.064, 0.193, 0.209;
ED-new 0.195, 0.040, 0.020; hidden commands passed (of 8) ED-old 5, 6, 7; ED-new 6, 5, 2. Not comparable: how far each run got depends
on when the model decided to stop. Markdown reads 0 in all six; build output 3-19K chars of 51-131K peak context; .scala reads 1-36K.
Needs a cap well above the expected cost (>= $0.80) so the budget does not shape behaviour. Ledger after: $9.3189 of $10.60.

## Round 10: tasks 1-3 in one session, cap $0.80 (2026-12-05)

Same arms as round 9, cap $0.80 (not reached: no run mentions the budget as a reason to stop; all six report Tasks 1-3 implemented).
Ceiling raised to 13.30. Work dir `.../scratchpad/bench/ed123b`. Ledger after: $13.1403 of $13.30.

| arm | costs | mean | hidden passed (of 8) | parent requests | verifications | build output chars | .scala Read chars | peak context | wall s |
|---|---|---:|---|---|---|---|---|---|---|
| ED-old | 0.767, 0.675, 0.737 | 0.726 | 7, 7, 7 | 81-99 | 30-50 Bash mill | 16K, 89K, 17K | 45-71K | 198-211K | 479-622 |
| ED-new | 0.289, 0.694, 0.660 | 0.548 | 6, 8, 8 | 51-82 | 15-32 compile/test | 12-17K | 28-55K | 141-196K | 500-750 |

- ED-new -25% mean cost (-7% without its cheapest run), 7.3 vs 7.0 hidden commands; the final `__.test` (ripple suites) passed only
  in ED-new (2 of 3). n=3 with a wide spread; treat the direction as likely, the size as unsettled.
- Verification runs halve (30-50 -> 15-32): each compile/test returns a compact verdict, so the model re-runs less. One ED-old run
  read 89K chars of mill output.
- No Markdown reads in any run: the plan text is in the prompt, so md helpers do not apply to this task.
- Cost is dominated by context growth: peak 141-211K tokens, 50-99 requests. The next lever for long edits is the context itself
  (checkpoint/compaction, results bound in the REPL instead of printed), not tool output size.

## Round 11: one session per task (ED-split) and compaction at ~90K (ED-compact) (2026-12-05)

Tasks 1-3, Haiku, cap $0.80 per run. Work dir `.../scratchpad/bench/ed123c`. Ceiling 15.50; ledger after: $14.8163 (ED-compact rep 3
refused by the gate). Reference: round 10 ED-new $0.29/0.69/0.66, hidden 6/8/8; ED-old $0.73 mean, 7/7/7.

| arm | costs | hidden passed (of 8) | requests | peak context | req > 100K | notes |
|---|---|---|---|---|---|---|
| ED-split | 0.248, 0.687, 0.576 | 8, 8, 8 | 75-111 | 119-146K | 13-57 | per session: task1 16-22 req / 53-56K; task2 28-44 req / 119-134K; task3 31-49 req / 93-147K |
| ED-compact | 0.100, 0.066 | 2, 2 | 38-53 | 85-87K | 0 | 1-2 compactions; after compaction the model no longer knew the REPL route (prompt-suffix instructions were lost), Bash mill was refused, it stopped mid Task 2 |

- ED-split: best quality of any arm (all 8 hidden commands in all 3 runs, incl. the ripple-suite `__.test`), mean cost $0.50 (ED-new
  $0.55). It does not stay under 100K: Tasks 2 and 3 each exceed it alone. Splitting further (per step) or compaction inside a task is
  still needed for cost.
- ED-compact: invalid as a test of compaction. The tool instructions lived in the prompt suffix, and compaction summarised them away;
  instructions must survive compaction (`--append-system-prompt` or a project CLAUDE.md), then rerun.

## Round 12: compaction with instructions in the system prompt (2026-12-05)

Tool instructions moved to `--append-system-prompt` (probe: an appended rule survives two auto-compactions). ED-compact = one
session, CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=9 (~88K); ED-split-compact = one session per task + the same compaction. Haiku, cap $0.80.
Work dir `.../scratchpad/bench/ed123d`. Ceiling 18.00; ledger after: $16.0430.

| arm | costs | mean | hidden passed (of 8) | requests | peak context | req > 100K | compactions | .scala Read chars | wall s |
|---|---|---:|---|---|---|---|---|---|---|
| ED-old (r10) | 0.767, 0.675, 0.737 | 0.726 | 7, 7, 7 | 81-99 | 198-211K | 49-56 | 0 | 45-71K | 479-622 |
| ED-new (r10) | 0.289, 0.694, 0.660 | 0.548 | 6, 8, 8 | 51-82 | 141-196K | 21-51 | 0 | 28-55K | 500-750 |
| ED-split (r11) | 0.248, 0.687, 0.576 | 0.503 | 8, 8, 8 | 75-111 | 119-146K | 13-57 | 0 | 78-130K | 693-1138 |
| ED-compact | 0.077, 0.184, 0.184 | 0.148 | 4, 6, 8 | 43-115 | 84-87K | 0 | 1-4 | 38-116K | 385-882 |
| **ED-split-compact** | 0.247, 0.263, 0.272 | **0.261** | 8, 8, 6 | 127-160 | 87-88K | 0 | 4-5 | 132-285K | 1231-1321 |

- Compaction keeps every request under 100K: no long-context premium. ED-split-compact: -52% vs ED-new, -64% vs ED-old, hidden 7.3/8
  (same as ED-new, above ED-old). Cost now varies little between runs ($0.25-0.27).
- ED-compact (single session) is cheapest but loses work: run 1 stopped after Task 2 (Task 3 not started), run 2 missed two
  commands; only run 3 passed all. The task list itself is compacted away. One session per task avoids that: each session starts
  with its task text.
- Price of compaction: more requests (127-160 vs 51-99) and re-reading. After each compaction the model reads the files again:
  .scala Read output 132-285K chars vs 28-71K without compaction. Wall time about doubles. Next lever: make the re-read cheap
  (an editTarget/brief helper, or the handoff carrying file:line anchors) so compaction costs fewer requests.
