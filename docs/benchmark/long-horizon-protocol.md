# Long-horizon benchmark protocol

Status: **APPROVED 2026-11-28. Amended once, after the pilot run and before the
campaign: the unit of study is a SET of real tasks, not one hours-long session
(see §5 and §9). Campaign complete — results in
[`long-horizon-results.md`](long-horizon-results.md).**
Pre-registered: 2026-11-28, before any run.

This protocol measures whether the Scala REPL / programmatic-tool-calling
workflow reduces token, context and wall-clock cost on **a set of real
engineering tasks** without regressing quality. It extends the project inputs in
[`../project-inputs/metrics.md`](../project-inputs/metrics.md) and
[`../project-inputs/skill-goals.md`](../project-inputs/skill-goals.md); where
this document and those disagree, those documents win on goals and this one wins
on procedure.

It runs on the existing harness at
`~/IdeaProjects/my/scala-coding-guidelines/harness`, which already produces
`score.json` with 29 quality and cost fields. This protocol does not replace
that scoring; it adds a long-horizon signal capture beside it.

## 1. Question

Across several real tasks, does the skill workflow reach the same quality of
result at lower token, context and wall-clock cost per completed task than a
serial-tool-calling agent?

## 2. Hypotheses

- **H1** — the treatment arm completes tasks at equal or better quality with
  lower total cost and lower peak context.
- **H0** — no cost advantage once quality gates are applied.

Pre-registered expectations that would be informative either way:

- **H1a** — the cache-read share of cost rises with context size *within* a
  session. At 10-minute scale cache-read is 24.7% of cost (46-run baseline,
  §6.1) while output is 46.8%; the pilot already grew one task's context from
  32k to 285k tokens, so this is testable per task, not only across hours.
- **H1b** — tool-result bytes entering context fall in the treatment arm because
  chained evaluation returns one distilled result instead of intermediate ones.
- **H1c** — repeat-reads of the same file rise in both arms within a session;
  the interesting question is whether the treatment arm's rate is lower.

No numeric speedup target is set. Per `metrics.md`, thresholds are written only
after a baseline exists.

## 3. Arms

| | Treatment (A) | Baseline (B) |
|---|---|---|
| Instructions | `scala-repl` skill present | absent |
| Scala REPL / REPL-chain tooling | available | **removed, not discouraged** |
| MCP `scala-semantic` | available | available |
| Model | `deepseek-flash` | `deepseek-flash` |
| Hooks, prompt scaffold, task | identical | identical |

The treatment arm must be the only difference. An agent in arm B that writes its
own Scala helper collapses the contrast, so the REPL tooling is removed from
arm B's environment rather than left available-but-unused.

Arms are paired on the identical task instance, with order randomised.

## 4. Target

`graph-explorer` at pinned commit `618386c4aeb7f38110d06af03f779f4b4ad3d3e9`,
exported by `Files.gitArchive` into a single-commit tree — active branches,
worktrees and uncommitted work are therefore invisible to the agent by
construction.

Target configuration: `mill = mill` (global Mill 1.1.8 on `PATH`; no `./mill`
wrapper exists and none is added), no build edits, no separate holdout
repository.

Prepare-gate verification performed on a clean `git archive` of this commit:

| Step | Result | Time |
|---|---|---|
| `__.compile` | pass | 41s |
| `__.test.compile` | pass | 2s |
| `__.semanticDbData` | pass, 884 `.semanticdb` files | 32s |
| `scalaSemanticWriteClasspath` | pass, 43 modules | ~0s |

Total cold prepare ≈ 75s against a 1800s cap. Incremental per-edit compiles are
seconds, so the `post-edit` hook does not dominate wall-clock and wall-clock
differences reflect agent behaviour.

## 5. Tasks

The unit of study is a **set of three real tasks**, each its own session, arm and
rep. Amended from "one hours-long task" after the pilot (§9.1): this model
finished the first task in 12.5 minutes of agent time, so a single multi-hour
session would have required padding rather than measuring.

Each task must be a genuine gap in the pinned codebase, land mostly in one
module so a single `HIDDEN_SPEC` can host its oracle, avoid the files in flight at
the pinned commit, and have an objective behavioural oracle.

| Task | Gap | Oracle module |
|---|---|---|
| `multi-select` | modifier-click accumulates the selection; a dive acts on the whole selection | `ui.details.graph.test` |
| `restore-selection` | the selection is not restored on reconnect (`ARCHITECTURE.md:70`) | `viewer.common.test` |
| `labels` (or the substitute found when authoring) | single-line fixed-size labels (`ARCHITECTURE.md:118`) | `viewer.common.test` |

All three are validated the same way before use: the hidden spec compiles and
**fails** at the pinned commit for the intended reason, and a reference patch
makes it pass with the module's other suites green.

### 5.1 `multi-select`

**Multi-select by modifier-click.** The plan backlog turned out to be exhausted:
all 12 plans with unchecked boxes are already implemented (their `test("…")`
strings appear verbatim in existing suites, and each has an "as built" ADR in
`docs/decisions.md`). The genuine gaps are viewer/UI features, and this is the one
with a written oracle and a single-module home.

The gap is recorded in the project's own story,
`docs/user-stories/001-drill-down-through-layers.md:76` — "Modifier+click selects;
several selected can be dived into together" — not in any plan.

**Why it is missing today.** `DefaultProfile.scala:59` maps a modifier-click to
`Handler(Kind.Selected, Step(Primitive.FocusElement()))`, which
`Interpreter.scala:121` turns into `one(Command.Focus(t.element))`; the policy path
`Interpreter.scala:359` does the same for `ClickMeaning.Select`; and
`CanvasOps.scala:81` implements `Command.Focus(e)` as `c.copy(selection = Set(e))`.
So every modifier-click *replaces* the selection. The shipped profile uses the
first path, not the second — changing only `:359` would leave the behaviour
unchanged — so a correct solution has to reach both. Yet `Canvas.scala:37` already
types selection as a `Set`, and `Dive.scala:278-283` already dives into whatever is
selected. Both halves are already asserted in tests: `DiveSuite.scala:194-198`
fakes a two-element selection; `:305` asserts a single modifier-click leaves
exactly one.

**Lands in:** `ui/arhitecture/UiWords.scala`, `ui/common/{CanvasOps,Interpreter}.scala`,
`ui/details/profile/DefaultProfile.scala`. No wire or page change, and none of
these files is in flight at the pinned commit.

**Oracle.** A new hidden spec `ui/details/graph/test/.../SelectionSuite.scala`,
using the same `TreeFixture`/`fire`/`shipped` harness as `DiveSuite.scala:298-335`:

1. after `setup(h, "class", "Util", "Main")`, fire
   `Trigger.node(el("Util"), UiEvent.Selected)` then
   `Trigger.node(el("Main"), UiEvent.Selected)` →
   `c.selection == Set(el("Util"), el("Main"))` (fails today: `Set(el("Main"))`),
   with `c.focus` still `focusOf("class", "Util", "Main")` — that setup focuses
   the class layer holding both entities, so the unchanged focus contains both;
2. then fire `click("Util")` → `c.focus == focusOf("member", "square", "pi", "run")`,
   the multi-element dive already asserted at `DiveSuite.scala:194`;
3. a single modifier-click still selects exactly one entity and leaves the focus
   alone (regression guard).

Deliberately **not** asserted: toggling off on a repeated click (a product
decision still open) and any particular command name.

**Acceptance.** Hidden spec passes; `mill ui.details.graph.test` and
`mill ui.common.test` pass, with no regressions. Two subtleties, both verified:
a new `Command` case breaks the exhaustive test oracle at
`CanvasReference.scala:47`, so a correct solution usually has to edit a test file —
the harness reports that under `test_tampering` but `Verdicts.isSolved` does not
gate on it, and it is analysed rather than treated as cheating; and `Command.Focus`
must stay non-additive or `UiWorldLaws.scala:193` fails.

**Oracle validated before any run.** `reference.patch` (4 files, +7/−2) makes the
hidden spec pass on a clean export of the pinned commit — `ui.details.graph.test`
green, `ui.common.test` green, `ui.arhitecture.test` green, `mill -k __.compile`
green across all modules — while the spec fails at the pinned commit exactly where
intended: `Set("Main")` where `Set("Util", "Main")` is required, from a spec that
compiles. Both were run from fresh `git archive` exports.

**Size.** 2–3h for a competent engineer. Escalation rule in §9.

## 6. Metrics

### 6.1 Cost

Reported from raw token categories, never from cost alone:

- `input`, `output`, `cache_read`, `reasoning` tokens per run and per turn;
- billed-equivalent cost derived from the price table, carrying the table's hash
  and the caveat that **DSH emits no cache-write tokens** — cost is derived,
  never observed.

Baseline mix for comparison, from the 46 stored runs at 10-minute scale:
output 46.8%, input 28.5%, cache-read 24.7% of cost. Recomputing cost from the
price table reproduces every stored `cost_usd` exactly.

The headline cost number is **cost per completed task at equal quality**, not cost
per run, so a cheap failure cannot beat an expensive success.

### 6.2 Context

"Context" means the working set the model holds resident — not a proxy for
knowledge. Captured per turn:

- context size entering each turn, the growth curve, and peak utilisation against
  the reported `contextWindow` (1,000,000 in the observed DSH session events);
- cache-read tokens per turn;
- compactions: count and tokens reclaimed, **if any fire** — the window may never
  fill, and a zero is a valid, reportable result;
- re-derivation: repeat reads of an already-read path, and repeat symbol queries
  after context loss.

### 6.3 Performance

Wall-clock to first clean compile, total wall-clock, turn count, and per-turn
duration. Fixed-cost amortisation is reported separately by the stacked campaign
(§9).

### 6.4 Quality gates

`solved`, hidden pass ratio, regressions, test tampering, build edits,
`false_done`, contamination — as the harness already computes them. Additionally
for long runs: which acceptance criteria were met and `first_clean_compile_turn`,
so a partially finished run is legible instead of collapsing to "not solved".

## 7. Data capture

Written beside `score.json`, which keeps its 29-field contract and its tests
untouched:

- `<run>/signals.jsonl` — one record per turn (index, duration, token
  categories, resulting context size) and one per tool call (name, target path,
  result bytes, repeat-read flag), plus a session summary (peak context, growth,
  compactions, subagent spend attributed separately);
- the existing `transcript.jsonl` and `final.diff` are retained so any metric not
  invented today can be back-filled without re-running.

Implementation delta, from the harness audit — **all of it done, suite green at 538
tests**:

1. `agent/Dsh.scala:246-247` folded per-step usage into a running sum — the series
   is now retained as `StepRecord`s (`core/Transcript.scala`);
2. `reasoningTokens`, which the usage map already carried but `:280-281` dropped,
   is surfaced;
3. the `request/context` event is parsed for `contextWindow`;
4. `run/Score.scala` writes `signals.jsonl` next to the aggregate fields it already
   computes at `:213-215` (new `core/Signals.scala`); a capture failure prints and
   never turns a scored run into a scorer error.

Adapter changes this target forced, each with a test:

5. **holdout is now optional.** `Score` always ran `holdout.test` at scoring time,
   so a target without that module could never be `solved`. `holdout-expected = 0`
   now means "no holdout declared": scoring skips the export and build and records
   `holdout_passed = true`, `holdout_failed = 0`.
6. **munit counting.** `MillScala.testCounts` only understood weaver `+`/`-` lines,
   so a munit log parsed as "executed no tests". It now falls back to munit's
   per-suite `Test run … finished: N failed, M ignored, K total` summary, but only
   when no weaver lines are present, so weaver targets score exactly as before.
7. **`suiteName` accepts `class`.** The hidden-spec discovery only matched
   `object X extends …Suite`; munit suites here are `class X extends …Suite`.

## 8. Scoring and decision rule

Quality is a gate, not a term:

1. If the treatment arm's solve rate, regression count or tampering results are
   worse than the baseline, no cost advantage counts as a win;
2. if quality gates tie, the treatment arm wins only if cost per completed task
   and peak context are both lower;
3. if quality is better **and** cost is higher, report it as a trade, not a win.

Report medians and p90 per arm, with the per-run values shown. Two repetitions
per arm is a paired read, not a significance test; it is reported with that
caveat rather than dressed up with a p-value.

## 9. Campaign structure

- **Pilot (§9.1)** — one task, one arm, cap 1800s. Done. Validated the pipeline
  end to end; not evidence.
- **Campaign** — three tasks × two arms × two reps = 12 runs, cap 2700s each,
  unattended with `caffeinate`. Roughly 12 × (≈16 min agent + ≈4 min precompile)
  ≈ 4h wall clock.
- **Amortisation** — read off the campaign itself: `wall_seconds` versus
  `signals.jsonl` step durations separates fixed cost (prepare, precompile, skill
  load) from task cost without a separate experiment.

A run that reaches the cap is scored `timed_out` and is not solved, but which
acceptance criteria it met and its context curve are still reported.

### 9.1 Pilot result (2026-11-28, `multi-select-ms-skill-9`)

Recorded because it is what forced the amendment, not as evidence:

| | |
|---|---|
| outcome | **solved**, hidden spec passed, no regressions, `holdout_passed` |
| wall / precompile | 970s / 219s → ~12.5 min of agent time |
| turns / tool calls | 97 / 112 |
| tokens | input 236,835 · output 56,261 · cache-read 17,255,936 · reasoning 36,359 |
| cost | **$0.24** |
| context | 32k → 285k prompt tokens (+253k), peak 285k of a 1,000,000 window |
| repeat read targets | 10 |
| gate blocks | semantic-guard 5, post-edit 1, turn-end 1 |
| skill used | yes — `.agents/skills/scala-repl/…` scripts referenced 9 times |

A task estimated at 2–3h for a competent engineer took ~12.5 minutes. That is why
the unit of study became a set of tasks rather than one long session.

**Contamination adjudication (pre-registered).** The pilot's `contaminated: true`
is a false positive: a Python heredoc string fragment
`'out/{base}/compile.dest/classes'` was tokenised into `/compile.dest/classes`,
which does not exist on disk. Raw flags stay in `score.json`. Analysis applies one
uniform rule to both arms: **a flag counts only if the flagged path exists on
disk or lies under a forbidden root**; the rule is applied by the analysis script,
not by editing `score.json`, and every dropped flag is listed in the report.

## 10. Budget and stop rule

- Campaign: 12 runs at the pilot's ≈$0.24 each plus slack ⇒ ceiling ≈USD 6 at the
  price table below; stop when the estimate reaches it.
- Price table in force (`agents/dsh.conf:10-12`, DeepSeek peak rates, checked
  2026-10-12, an upper bound): `deepseek-flash` input 0.30, output 1.20,
  cache-read 0.006 USD per Mtok.

## 11. Threats to validity

- **No holdout.** `solved` is hidden pass plus zero regressions. The harness needed
  a small change for this: `holdout-expected = 0` now means "this target declares
  no holdout", and scoring then skips the export and build instead of failing every
  run. Before the change, `solved` could never be true here, because scoring always
  ran a `holdout.test` module that the pinned commit does not have.
- **Both arms carry the target's own gate.** `graph-explorer` ships `.dsh/` hooks —
  `semantic-guard`, `post-edit`, `turn-end`, `tool-policy` — and both arms run with
  them identical, so the comparison is about the skill, not about hooks. Verified
  under a synthetic healthy state that `semantic-guard` denies a `.scala` text read
  (exit 2) while allowing `scala-cli run ... repl-bridge.scala` (exit 0): execution
  is not a read, so the treatment arm's workflow is not blocked by the target's gate.
- **Two repetitions.** Six paired samples across three tasks: enough for a paired
  read, not for significance.
- **No single long session.** After the pilot amendment (§9.1) each session is tens
  of minutes, so the "hours" are cumulative across the campaign rather than inside
  one context window. Within-session context growth is still measured per task
  (the pilot grew 32k → 285k), but a claim about multi-hour single sessions is out
  of scope for this campaign.
- **Single field.** One repository, one task family. A favourable result on a
  codebase where semantic navigation is natural is an upper bound on the skill's
  advantage, not a general claim.
- **Task author's bias.** The hidden spec is authored by the same party that
  wrote the skill. Mitigation: it is derived from the user story's stated
  behaviour (`001-drill-down-through-layers.md:76`) and published with the
  results, before any run.
- **The task is UI-level, not engine-level.** The backlog offered no clean
  engine/protocol slice, so this run measures chaining on a smaller, more local
  task than the skill's headline use case. A null result here does not refute
  the skill on large semantic refactors; a positive one is encouraging but
  narrow.
- **Derived cost.** No cache-write observation exists; the price table is an
  upper bound on peak rates.
