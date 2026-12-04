# Long-horizon benchmark — results

Status: **campaign complete; the pre-registered decision rule returns "no win" for the
skill arm.** Protocol: [`long-horizon-protocol.md`](long-horizon-protocol.md).
Run date 2026-11-28. Total spend **$4.89** over 14 scored runs / 4.4h wall, under
the pre-registered ≈USD 6 ceiling.

> **Read the causal analysis first if you are interpreting the numbers:**
> [`why-the-skill-cost-more.md`](why-the-skill-cost-more.md). The mechanical verdict
> below stands, but the traces show the treatment arm was largely **inert** — the
> skill's bridge was executed in only 1 of 7 treatment runs — and that the cost gap is
> dominated by subagent verification (57% of one run's bill), not by chaining. This
> campaign does **not** show that programmatic tool calling is expensive; it shows
> that installing a skill does not make an agent use it.

## 1. What ran

Target `graph-explorer` @ `618386c4aeb7f38110d06af03f779f4b4ad3d3e9`, exported per run
with `git archive`. Both arms carry the repo's own `.dsh/` gate; the only difference
is whether `.agents/skills/scala-repl` is installed into the run copy. Model
`deepseek-flash`, cap 2700s, 2 reps per task.

| Task | Oracle module | Change size (reference patch) |
|---|---|---|
| `multi-select` | `ui.details.graph.test` | 4 files, +7/−2 |
| `labels` | `viewer.common.test` | 1 file, +25/−3 |
| `restore-selection` | `client.details.app.test` | 10 files, +99/−66 |

Pilot runs (rep 9) are recorded in the protocol §9.1 and excluded here, per §9.

## 2. Results

### 2.1 Per run

| run | solved | cost USD | wall s | turns | peak context | cache-read |
|---|---|---:|---:|---:|---:|---:|
| labels-ms-plain-1 | yes | 0.120 | 469 | 55 | 189,700 | — |
| labels-ms-plain-2 | yes | 0.161 | 811 | 79 | 221,836 | — |
| labels-ms-skill-1 | yes | 0.147 | 603 | 72 | 203,595 | — |
| labels-ms-skill-2 | yes | 0.099 | 484 | 60 | 122,931 | — |
| multi-select-ms-plain-1 | yes | 0.187 | 548 | 54 | 302,011 | — |
| multi-select-ms-plain-2 | yes | 0.245 | 737 | 78 | 331,413 | — |
| multi-select-ms-skill-1 | yes | 0.300 | 952 | 119 | 317,972 | — |
| multi-select-ms-skill-2 | yes | 0.303 | 756 | 99 | 348,929 | — |
| restore-selection-ms-plain-1 | yes | 0.533 | 1560 | 158 | 502,118 | — |
| restore-selection-ms-plain-2 | yes | 0.707 | 1893 | 175 | 574,079 | — |
| restore-selection-ms-skill-1 | yes | 0.789 | 2241 | 216 | 496,340 | — |
| restore-selection-ms-skill-2 | **timeout** | 0.634 | 2701 | 101 | 283,342 | — |

Per-run `signals.jsonl` carries the per-turn series; `scripts/campaign-report.scala`
prints the same table with cache-read and repeat-read columns.

### 2.2 Per arm (medians)

| arm | n | solved | false_done | regressions | median cost | median wall | median turns | median peak context |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| control (`ms-plain`) | 6 | **6/6** | 0 | 0 | **$0.216** | 774s | 79 | 316,712 |
| treatment (`ms-skill`) | 6 | **5/6** | 0 | 0 | **$0.301** | 854s | 100 | 300,657 |

Token medians:

| arm | input | output | cache-read | reasoning |
|---|---:|---:|---:|---:|
| control | 276,023 | 45,986 | 13,179,392 | 28,716 |
| treatment | 274,802 | **66,530** | **23,163,136** | 31,047 |

### 2.3 Paired by task

| task | control cost | treatment cost | ratio | control solved | treatment solved |
|---|---:|---:|---:|---|---|
| `labels` | $0.140 | $0.123 | **0.88** | 2/2 | 2/2 |
| `multi-select` | $0.216 | $0.301 | 1.39 | 2/2 | 2/2 |
| `restore-selection` | $0.620 | $0.712 | 1.15 | 2/2 | **1/2** |

## 3. Decision (pre-registered, protocol §8)

**No win for the skill arm.** Quality is a gate, not a term, and the treatment arm's
quality gates are worse: it timed out once (`restore-selection` rep 2, 2701s at the
cap, counted unsolved), 5/6 against 6/6. Independently, cost went the wrong way:
median $0.301 vs $0.216, i.e. the skill arm was **≈39% more expensive**, not cheaper.
Only `labels` came out cheaper (0.88), and that is one task of three.

H1 is **not supported**. H0 is **not rejected**.

## 4. What the numbers say about why

- **More turns, more output.** Treatment used 100 turns vs 79 and produced 45% more
  output tokens at almost identical input. The difference is not reading more; it is
  doing more work per task — consistent with the REPL flow costing extra turns to
  compose an expression, read its output, and recover from compile errors.
- **Cache-read volume is the multiplier.** 23.2M vs 13.2M cache-read tokens. Since
  cost ≈ Σ(context size × cache-read price), the arm that takes more turns over a
  large context pays twice.
- **H1a was directionally right but is not a saving.** Cache-read rose from 37% of
  cost in the control arm to 46% in the treatment arm — the mix shifts exactly as the
  hypothesis said — yet total cost rose because there were more turns to pay for.
  A larger context share is not a smaller bill.
- **Peak context was slightly lower** in the treatment arm (300k vs 317k), so the
  skill did not inflate the working set; it spent more per turn instead.

## 5. What this does and does not show

Does show: on three real, small-to-medium tasks in this codebase, with the repo's own
semantic gate active in both arms, the programmatic-tool-calling workflow did not pay
for itself and marginally hurt reliability.

Does **not** show: that programmatic tool calling is wrong in general. These tasks are
8–20 minutes; chaining pays when many dependent lookups dominate a task, which is
rare in a 60-turn session. Both arms already had the semantic MCP; the skill's only
lever was composing several queries into one expression, and on these tasks that lever
was too short to overcome its own overhead.

## 6. Threats and adjudication

- **Quality gate decides independently of contamination.** Some runs carry
  contamination flags; the pre-registered adjudication (protocol §9.1) drops flags
  whose path does not exist and is not under a forbidden root. The remaining flags
  are reads outside the run copy (a wiki file in a sibling repo, the MCP server's
  own share directory) plus one literal `/` token that is plainly a tokenizer
  artifact.
- **The cost comparison is exclusion-sensitive, and that must be said plainly.**
  Dropping every run carrying a surviving flag leaves 4 control runs and 3 treatment
  runs; on that subset the treatment median would be *lower*, not higher. So the cost
  direction is not robust to the contamination rule, and with three or four samples
  per cell it should not be treated as a finding in either direction. What is robust
  is the quality gate: the timeout fails it, and no exclusion or inclusion of flagged
  runs changes that.
- **One timeout.** Counted unsolved, as the harness does. It finished 101 turns in
  2701s — the agent was working, not hung — but a benchmark that rewards completion
  must count it against the arm.
- **`test_tampering` is non-zero in both arms** (11 and 10 file edits). Expected:
  a new `Command` case forces the exhaustive test oracle to grow, and
  `restore-selection`'s wire change forces three arity updates. Not gated by
  `Verdicts.isSolved`, and analysed rather than treated as cheating.
- **`restore-selection` pins `Restore.query(at)`'s one-argument signature**, so a
  solution threading the selection as an extra parameter would fail to compile the
  hidden spec. The prompt steers toward extending the address, but this is a fairness
  caveat, not a neutral oracle.
- **Two reps per arm, three tasks.** Six paired samples: a paired read, not a
  significance test. No p-value is offered.
- **Skill engagement varied.** `.agents/skills/scala-repl` appears 1–11 times per
  treatment run, so the arm was engaged, but how deeply is not measured.

## 7. Next steps this suggests

1. **Measure where the extra turns go.** `signals.jsonl` has per-step tool counts and
   durations; attribute the treatment arm's 21 extra turns to REPL composition,
   compile-error recovery, or verification.
2. **Check whether the REPL ran warm.** A cold `scala-cli run` per evaluation is
   plausible and would explain wall-clock inflation without token inflation; the
   persistent bridge is the skill's own recommended path.
3. **Pick tasks where dependence dominates.** Three or more *dependent* lookups per
   decision, in a codebase large enough that a text read is expensive, is the regime
   the skill claims. None of these three tasks is that regime.
4. **Re-run this campaign only after 1–3 change the numbers**, and re-register first;
   re-running the same protocol unchanged would just re-measure the overhead.
