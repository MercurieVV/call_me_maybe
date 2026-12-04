# Tiered-agent benchmark protocol

Status: **DRAFT 2026-11-29 — not approved, nothing run.** Pre-register before the first
scored run; amend only with a dated note, as in
[`long-horizon-protocol.md`](long-horizon-protocol.md).

Goals and acceptance gates come from
[`../project-inputs/metrics.md`](../project-inputs/metrics.md); this document owns
procedure. Lessons carried over from the previous campaign
([`why-the-skill-cost-more.md`](why-the-skill-cost-more.md),
[`improvements.md`](improvements.md)):

- documentation does not change agent behaviour; routes must be **forced by the harness**;
- the previous treatment was inert (bridge never executed) — engagement is a gate here;
- parent and worker were the same cheap model, so delegation had no price margin;
- tasks did not need dependent lookups, so chaining had nothing to save;
- turns, not payload bytes, drive cost (context × turns via cache-read).

## 1. Question

Does an expensive parent agent plus a cheap worker that drives a persistent Scala REPL
(in-process SemanticDB index) solve tasks at equal quality for lower cost and a smaller
parent context than (a) bash + MCP and (b) code mode — and at which task dependency
depth does it cross over?

### 1.1 Hypotheses

Two separate mechanisms, measured separately:

- **H-chain** — chaining dependent operations inside one REPL evaluation removes
  intermediate round trips and intermediate output from the caller's context. Effect
  should grow with dependency depth and show already on short tasks (E1, E2a).
- **H-state** — persistent state is reused across tasks in one session: the in-process
  index, REPL bindings and helpers, facts the worker already found. Effect should grow
  with session length (E2c). Expected to be the larger effect.
- **H-context** — in long sessions the baseline parent's cost per task *rises* (context
  grows, every turn re-reads it), while the tiered arm's stays flat or falls, because
  bulky state lives in the REPL, outside every model's context.

Three kinds of state with different costs:

| State | Lives in | Cost to keep | Expectation |
|---|---|---|---|
| index, bindings, helpers | REPL process | none (no tokens) | keep for whole session |
| worker conversation | Haiku context | re-read each worker turn; 5× past 100K | short threads + digest beat one long thread |
| parent context | Sonnet context | re-read each parent turn at 20× Haiku price | keep decisions only |

## 2. Models and prices

Live pricing page (platform.claude.com/docs/en/about-claude/pricing), read 2026-11-29, per MTok:

| | Input | 5m cache write | 1h cache write | Cache read | Output |
|---|---:|---:|---:|---:|---:|
| `claude-sonnet-5-5` (parent) | 2.00 | 2.50 | 4.00 | 0.10 | 10.00 |
| `claude-haiku-5-5` (worker), prompt ≤100K | 0.10 | 0.125 | 0.20 | 0.01 | 0.50 |
| `claude-haiku-5-5` (worker), prompt >100K | 0.50 | 0.625 | 1.00 | 0.05 | 2.50 |

Haiku's tier is per request, and prompt length includes cache reads and writes. Sonnet has
one flat rate up to 1M. All cost figures are recomputed from the per-message usage fields
with this table.

Measured while drafting: one fresh Haiku subagent (a single web fetch) cost ≈ $0.003, of
which ≈ $0.0024 was the 18.9K-token system prompt cache write. **This is the fixed cost
of starting a worker thread**, and it is what the fresh-worker variant pays on every task.

Fixed settings, identical in every arm: parent effort `medium`, worker effort `low`
(both explicit; Sonnet 5.5 defaults to `high`, Haiku 5.5 to `medium`), adaptive
thinking, same system prompt scaffold, same hooks except the route-forcing ones (§3).

### 2.1 Break-even model (pre-registered expectation)

Parent turn ≈ `ctx × 0.10e-6 + out × 10e-6`; at 150K context and 600 output tokens
≈ **$0.021**. Worker turn at 30K context ≈ **$0.0006** (≈35× cheaper). One delegation
costs the parent ≈ 1–2 turns plus the result kept resident:
`result_tokens × remaining_turns × 0.10e-6`.

Delegation pays when it removes **≥ 2–3 parent turns**, or keeps intermediate output
out of the parent: 10K tokens × 50 remaining turns ≈ $0.05 saved.

**Haiku price cliff:** prompts over 100K cost 5×. A long-lived worker thread that
accumulates context loses most of its margin. Bulky data stays bound in the REPL, not in
the worker's context; worker prompt size is a tracked metric (§6) and crossing 100K is
reported per run.

## 3. Arms — 2 × 3 factorial

| | bash + MCP | code mode | Scala REPL (in-process index) |
|---|---|---|---|
| **no worker** (Sonnet alone) | **B0** standard | **B1** | **T1** |
| **Haiku worker** | **W0** | **W1** | **T2** proposal |

- *bash + MCP*: shell, file tools, `scala-semantic` MCP. No REPL, no code-execution tool.
- *code mode*: Sonnet writes scripts that call the same MCP tools programmatically
  (Claude Code code mode, or API programmatic tool calling). No Scala REPL.
- *Scala REPL*: the persistent bridge with `repl-init.scala` helpers, **pre-started warm**
  by the harness. MCP `scala-semantic` removed; direct `.scala` reads refused.
- *worker* rows: the parent may not use the retrieval tools itself; retrieval only via the
  worker (harness-enforced, not instructed). One worker thread per root, reused.

Contrasts: worker effect = W* − B*/T1 per column; tool-surface effect = across columns
within a row; interaction = whether the worker helps more with the REPL than with
bash + MCP. A T2 win without W0 does not show that the Scala REPL is the cause.

Control pair (optional, cheap): T2 with Sonnet as worker — shows how much of the gain
is the price ratio rather than the architecture.

## 4. Experiments

### E1 — mechanism replay (no LLM, run first)

Fixed query workloads, each answered by a scripted call sequence per surface (serial MCP,
bash + grep, JS code mode → MCP, Scala REPL chain). Measure bytes/tokens that would enter
the caller's context, round trips, wall-clock latency (cold and warm). Deterministic, so
3 repetitions suffice. Gives the **upper bound** of any saving; if the bound is small
for a depth stratum, E2 skips that stratum.

### E2a — query tasks by dependency depth

Questions with gold answers computed from SemanticDB on a pinned target:

| Stratum | Shape | Example |
|---|---|---|
| d1 | one lookup | signature of `X.f` |
| d3 | chained | symbol → members → usages of one member |
| d5+ | fan-out + filter | transitive callers of `X.f` in module M touching type T |
| bulk | large result, small answer | count/rank over all usages of a type |

2 tasks per stratum, all 6 arms, 5 reps. Expected result: a cost-versus-depth curve with
a crossover, not a single verdict.

### E2b — real edit tasks

Reuse the three graph-explorer tasks (hidden-spec oracles, pinned commit
`618386c4…`). Only B0, B1 and the best worker arm from E2a; 3 reps each.

### E2c — long sessions (state reuse)

A **sequence of 6–8 related tasks in one session**, same root, mixing queries and edits,
where later tasks need facts or code areas that earlier tasks touched (for example:
locate a subsystem → list its callers → change one method → find tests affected →
extend the change → verify a related invariant). Gold answers per step; edits checked by
hidden specs at the end of the sequence.

Arms: B0, B1, T1, T2 (W0 if budget allows); 3 reps.

**Ablation of T2** — separates state reuse from chaining:

| Variant | REPL state between tasks | Worker thread |
|---|---|---|
| T2-full | kept | reused, digest handoff when it nears 100K |
| T2-reset-repl | reset after each task | reused |
| T2-fresh-worker | kept | new thread per task, given the REPL fact digest |
| T2-reset-all | reset | new per task |

T2-reset-all ≈ chaining only; T2-full − T2-reset-all ≈ value of state.

Key output: **marginal cost of task k** (k = 1…8) per arm. H-context predicts a rising
curve for B0 and a flat or falling one for T2-full.

## 5. Gates (quality first, then cost)

A run counts only if:

1. **Correct** — E2a: exact match with the gold answer (symbols and types exact; set
   answers compared as sets). E2b: hidden spec passes, no regressions, no false "done".
2. **Engaged** — the arm's route was actually used: REPL executed in T*, worker called in
   W*/T2, no forbidden tool used (any use = environment leak, run invalid, re-run).
3. **Clean** — no cross-root contamination, no transport failure (retry once, then mark
   invalid, never score a broken run).

An arm whose solve rate is below B0's loses, whatever its cost.

## 6. Metrics

| Kind | Metric |
|---|---|
| Primary | $ per solved task, total and split parent / worker |
| Context | parent context integral Σ context tokens over turns; parent peak context; tool-result tokens resident in the parent |
| Delegation fidelity | worker answer correct vs gold; **re-fetch rate** (parent re-reads data the worker already returned) |
| Worker health | worker prompt size per turn; runs crossing 100K; worker turns per request |
| Latency | median and p90 wall-clock; REPL cold vs warm start time |
| Session (E2c) | marginal cost and parent turns per task position k; slope of parent context over the session; compaction events; **state hit rate** (later tasks using a binding/fact created earlier); re-derivation count (same lookup recomputed) |
| Diagnostic | parent turns; tool calls by type; verification tail (repeated builds, subagent verification) |

Subagent spend is always counted and shown separately; verification subagents launched by
the parent are tracked as their own line, not as worker spend.

## 7. Analysis

- Paired by task instance; arm order randomised per task.
- Report medians and p90; bootstrap 95% confidence interval for the paired cost ratio
  (arm / B0) per stratum.
- No numeric speedup target. Decision per stratum:
  - **win**: gates pass and the confidence interval of the cost ratio lies below 1;
  - **loss**: gates fail, or the confidence interval lies above 1;
  - otherwise **inconclusive**.

## 8. Budget

**Ceiling: $5.50 computed cost** (usage × §2 prices); $2 when set 2026-11-29, raised to $5.50 on 2026-12-03 after the pilot (the runner constant is `Ceiling`). The full design above
(≈ $215) does not fit; it stays as the design to scale to if the pilot shows an effect.
Under the ceiling the campaign is a **feasibility pilot**, n = 1 per cell, no inference —
it can show direction and break mechanics, not significance.

**Quota guard (2026-12-03):** the runs also have to fit the subscription five-hour window. Before each
run the runner reads the latest `rate_limit_event` five-hour utilization from the newest `stream.jsonl`
under the work dir (ignoring a window that has already reset) and refuses to start at utilization
≥ 0.85; utilization before and after is recorded in `score.json` (`quota`). The `matrix` command stops
the whole matrix on a ceiling or quota refusal.

| Step | Runs | Cap per run | Max |
|---|---|---:|---:|
| E1 replay | scripted | $0 | $0 |
| Smoke test of runner + isolation (Haiku as parent, 1 tiny task) | 1 | $0.02 | $0.02 |
| E2c-recon: 8-question read-only sequence (§9.3), B0 vs T2-full | 2 | $0.50 | $1.00 |
| E2c-edit: plan Task 1 after the recon sequence, same session, B0 vs T2-full | 2 | $0.35 | $0.70 |
| Reserve | — | — | $0.28 |

E2a is folded into E2c-recon: its questions span d1 to d5+. Each run has a hard per-run
cap (stop and mark unsolved when reached; verify how the pinned CLI enforces a dollar cap
in `-p` mode). The runner sums usage after every run and refuses to start a run that
could cross the ceiling. Order: E1 → smoke → E2c-recon → E2c-edit; stop early if E1 shows
no headroom.

## 9. Decisions

Decided 2026-11-29:

| Decision | Choice |
|---|---|
| Harness | Claude Code headless (`claude -p`), CLI version pinned for the whole campaign |
| Code mode (B1, W1) | Claude Code Code Mode (`CLAUDE_CODE_EXPERIMENTAL_CODE_MODE=1`); experimental, so the version pin matters |
| Target (all experiments) | `graph-explorer` @ `618386c4aeb7f38110d06af03f779f4b4ad3d3e9`, exported by `git archive` per run, prepare gate as in the long-horizon protocol §4 |

### 9.1 Harness setup per run

- **Isolation:** fresh `CLAUDE_CONFIG_DIR` per run, so the operator's global
  `CLAUDE.md`, hooks, plugins and skills (caveman, superpowers, rtk, scala-repl guard)
  never enter a run. Only the arm's own project `.claude/` is present.
  MCP via `--strict-mcp-config --mcp-config <arm>.json`.
- **Models:** parent `--model claude-sonnet-5-5`; worker as a project subagent
  (`.claude/agents/scala-repl-investigator.md`, `model: haiku`). Verify from the
  transcript usage that the worker really ran on `claude-haiku-5-5`. Effort set
  explicitly per §2; verify the exact setting name against the pinned CLI version.
- **Code mode axis:** B0, W0, T1, T2 run with Code Mode **off**; B1, W1 with it **on**.
  The Scala REPL arms keep Code Mode off so chaining has exactly one surface per arm.
- **Route forcing:** per-arm `permissions.deny` / `--disallowedTools` plus PreToolUse
  hooks in the arm's settings: B* — no Scala REPL; T* — no `scala-semantic` MCP,
  direct `.scala` reads refused; W*/T2 parent — retrieval tools denied, only the Agent
  tool reaches them.
- **Warm REPL:** T1/T2 start the bridge and load the index before the agent starts;
  that time is reported as setup, not task time.
- **Usage:** recompute cost from the per-message `usage` fields of the run transcript
  and its subagent transcripts, with the §2 prices. Do not use a subscription-billed
  total; it is not a dollar cost.
- **Runner:** a Scala CLI script (`scripts/bench-run.scala`): export → prepare → write
  arm config → `claude -p` → collect transcripts → hidden specs / gold answers →
  `score.json`. Reuse oracles and hidden specs from
  `~/IdeaProjects/my/scala-coding-guidelines/harness`.

### 9.1a Isolation probe under the subscription (2026-12-03)

Billing is the subscription (OAuth), so `--bare` (API key only) is out. A Haiku probe
(`claude -p --setting-sources project --strict-mcp-config --mcp-config <empty>`, $0.0018) showed:
user `CLAUDE.md`, user hooks (caveman, superpowers, rtk, guards), user skills and user plugins are
**not** loaded; 24 built-in tools, built-in plugins and skills only. One plugin still arrives
from the environment (`orca-agent-view`, injected by the Orca app); the runner unsets its env.
The `result` event carries `total_cost_usd` and per-model `modelUsage` at list prices
(`costBasis: list`) even on the subscription, so the $5.50 ceiling is enforced on that figure, and
cross-checked by recomputing from token counts.

Claude Code writes the prompt cache with **1-hour** entries (Sonnet $4.00/MTok, not the 5-minute
$2.50). E1 priced returned text at the 5-minute rate, so it understates what returned text costs;
the gap between chaining and serial calls is slightly larger than E1 reports.

### 9.2 Still open

1. Pin the worker to Haiku (§9.4).
2. `bench-run.scala`, smoke test, E2c pilot.
3. Before any agent run: the REPL helper `usagesOf` must de-duplicate occurrences, and agents must
   be told that scala-semantic MCP lines are 0-based (E1 findings 4 and 6).

Done 2026-12-03: **matrix** ([`tiered-agent/matrix-results.md`](tiered-agent/matrix-results.md)):
B0 n=3 vs tiered n=4, −37% cost, −63% parent context, 2.5× wall-clock, equal quality; B1 blocked
(code mode absent in headless CLI); stopped at the five-hour quota guard, $4.88 ledger.

Done 2026-12-03: **pilot** ([`tiered-agent/pilot-results.md`](tiered-agent/pilot-results.md)),
n = 1. Over the recon + Task 1 session T2 cost $0.529 against B0's $0.824 (−36%), with 65% less
parent context summed over turns, at 2.3× the wall-clock time. Task 1 quality was equal (hidden specs
and 843 tests pass in both). Recon was 6/8 vs 7/8, and the differences trace to an ambiguous Q7 and
an under-specified Q5 gold. The Haiku worker crossed the 100K price tier in 7 of 35 requests. Spend
$1.40 of $2.

Done 2026-12-03: **E1** ([`tiered-agent/e1-results.md`](tiered-agent/e1-results.md)). Chaining
cut the caller's cost ≈ 4× against serial MCP and ≈ 2.3× against bash at full coverage. Scala
REPL and code mode cost the same; the REPL was ≈ 3.5× slower. Headroom exists, so the pilot goes ahead.

Done 2026-12-03: the 8 recon questions with gold answers are in
[`tiered-agent/recon-8de661c.json`](tiered-agent/recon-8de661c.json): d1 ×2, d2 ×2, d3 ×1
(an empty-answer trap: only tests call `SceneDiff`), d5+ ×1 (browser mark → `Marks.add`,
five hops), bulk ×2 (36-file affected-test set). Gold was derived with scala-semantic on a
fresh export of `8de661c` (build 47 s, 248/248 sources indexed).

### 9.3 Task source: the source-changes plan

Chosen 2026-11-29 from graph-explorer's plans:
`docs/superpowers/plans/2026-11-16-source-changes.md`. It is the only plan with
structured tasks and named tests.

- **Start commit:** `8de661c`, the parent of the implementing commit `e864d70`.
  The plan is added in `e864d70` itself, so the agent receives the plan text as task
  input, and the plan file is absent from the run copy.
- **Four tasks, each building on the previous one:**
  1. pure edit + shift of marks: `TextDiff` (new), `Marks`, 15 named tests;
  2. canvas applies a text change: `Retexts` (new), `Canvas`, `CanvasOps`,
     `SceneOps`, `SceneDiff`, `Interpreter`;
  3. viewer refreshes code: `Draw`, `Codecs`, ws `InlineCompose`, `SceneDraw`,
     `WsHost`, `Session`;
  4. page flashes changes: `View`, `Page`, `LayoutOps`, docs.
- **Size of `e864d70`:** 44 files, +949 −71 (code part about +490); Task 1 alone is
  +70 in `domain` plus `Marks`.
- **Oracles:** the suites from `e864d70` used as hidden specs — `TextDiffSuite`
  and `MarksSuite` (Task 1); `RetextsSuite`, `RetextCanvasSuite`,
  `SceneDiffSuite`, `DiveSuite` (Task 2); viewer suites (Task 3); `ViewSuite`
  (Task 4). Later commits (`16aa9e3`, `7d4fbbd`, `6662f44`, …) change these files,
  so the oracles are taken from `e864d70`, not from HEAD.
- **Under the $2 ceiling:** only the recon sequence (read-only questions the four tasks
  need answered, gold from SemanticDB at `8de661c`) plus the Task 1 edit. Tasks 2–4 as
  edits wait for a larger budget.

### 9.4 Observations while preparing (2026-11-29)

From this design session's own use of the existing investigator worker:

- **The worker did not run on the cheap model.** `scala-repl-investigator` resolved to
  `claude-opus-5-5`; its definition does not pin `haiku`. Two requests used ≈ 69K and
  ≈ 79K tokens. The T2/W* arms must pin the model and check it in the transcript (§5
  "Engaged").
- **The persistent state was lost once.** The first evaluation exceeded the bridge's 60 s
  eval timeout; the bridge restarted the REPL and every binding was lost (generation
  changed). State reuse depends on this not happening. Record REPL restarts per run and
  treat a restart as a lost-state event in the E2c metrics.
- **The worker is slow.** 307 s / 35 tool uses and 374 s / 39 tool uses per request, with
  several retries against the shell guard and REPL syntax. Wall-clock is a guardrail
  metric, not only a diagnostic.
- **The state that survived was reused.** The follow-up request ran in the same
  generation on the bindings already loaded (`git`, `commits`, `idx`), with no
  errors. This is the H-state mechanism the experiment tests.
