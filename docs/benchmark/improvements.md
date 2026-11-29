# Possible improvements — working note

Status: 2026-11-29. Every number below was measured in this repository's long-horizon campaign
(`multi-select`, arm `ms-skill-nomcp`) or in a live REPL against the graph-explorer index.
Notation: **measured** = observed in a run; **inferred** = mechanism, not yet demonstrated.

## The economics that decide the design

- A marginal turn costs about **$0.002** (≈610 output tokens, ≈136 k cached context re-read).
- 13 KB of payload costs about **$0.001**.
- Cost split, `multi-select-ms-skill-nomcp-7`: output $0.095, cache-read $0.105, input $0.069.

So turns, not payload bytes, are the lever, and payload matters mainly through the context it keeps
resident. Mean measured densities: MCP `annotated_source` 13.4 KB/call, `brief` 2.3 KB for 11
symbols, `bodyOf` 4.1 KB for one method, a thin REPL print 0.73 KB.

Where a REPL-arm run's turns went (`rep 3`, 139 turns): REPL 35, `job_output` 29, other bash 27,
`mill` 15, read/grep/edit/skill 17.

## Tried, measured, did not work — do not repeat

| Intervention | Target | Result |
| --- | --- | --- |
| "Batch a whole stage per evaluation" in `SKILL.md` | fewer turns | 154 → 133/103/164 turns; no effect |
| Delegation routing rule (45 KB of instructions, explicit trigger) | delegation by the parent | **0 delegations in 8 runs**, with `subagent` available in every run |
| `brief`/`bodyOf`/`srcs` documented in `SKILL.md` + arm instructions | denser reads | **4 of 45** evaluations used them (`rep 8`) |
| Bridge refusal of direct `.scala` reads | thin reads | in-REPL reads **22 → 1**, REPL calls 45 → 35, but turns 128 → 139 and cost $0.285 → $0.314: the spend moved into `job_output` (29 turns) and other bash (27) |

The invariant: **documentation does not change behaviour in this configuration.** Every measured
behavioural change came from a hook, a bridge refusal, or a harness step.

## Levers, by layer

### 1. Harness enforcement (no model cooperation needed)

- **Ban background jobs in this arm.** 29 `job_output` turns in `rep 3` collected results the REPL
  could have returned synchronously. Deny `&`, `nohup`, `disown` in the guard. *Expected: up to 29
  turns (~$0.06).* Measured that the pattern exists; the ban itself is unproven.
- **One verification per module.** 15–25 `mill` runs per run, each a turn plus up to 6.6 KB; the
  workspace's `turn-end` gate already rechecks touched modules. Deny repeats and point at the gate.
  *Expected: 10–20 turns.*
- **Cap every tool result** (`--bytes` on evaluations; truncate with head/tail and a note). *Expected:
  lower peak context, which is roughly half the cache-read bill.* Inferred.
- **Mid-run checkpoints instead of one pre-phase.** The budgeted pre-phase cut the parent 31 turns
  and $0.09 for a $0.0305 worker (rep 6 → rep 7). Repeat it after the first edit and before
  verification, each with a hard cap. *Expected: 15–30 parent turns each.*

### 2. REPL state (`repl-init.scala`)

- **Composite queries**, pre-written so the model supplies only arguments:
  `whereIs(regex)` (brief + usages + top files), `impactOf("Owner.x")` (callers, owners, tests),
  `editTarget("Owner.x")` (body + imports + neighbouring tests). This is the shape that makes MCP
  tools cheap: one call answers several questions, and the *helper* decides the output shape.
- **`fact(name, value)` registry + `digest()`** — a few hundred bytes of current bindings and
  distilled facts, so the parent quotes instead of recomputing, and can rehydrate after a rotation.
- **`checkpoint()` / `restore()`** — dump task state, facts and bindings; start a fresh generation from
  it. The only lever that attacks the quadratic part of cost (context × turns), since cache-read is
  17.5–31 M tokens per run.

### 3. Worker

- Exempt the pre-phase worker from the `.scala` read refusal, or scope the refusal to the parent
  session: the ban raised the worker from 12 to 20 steps ($0.0305 → $0.044).
- Worker cost is dominated by scope, not model choice: `deepseek-flash` is already the cheapest route
  (`deepseek-v4-flash` costs more), and tightening the request cut cost **3.6×** with equal output
  quality.

### 4. Parent context

- Only decisions in the parent: briefs in, digests out, bulky values bound in the REPL and never
  printed.
- Keep one worker thread per root and reuse it; the contract already says this, nothing implements it.

## Measurement prerequisites — fix before trusting any headline

- **Contamination excludes runs.** Both arms are flagged on our own artifacts (`bash: /out`,
  `bash: /test`, `bash: /.repl-session`), so 6 of 12 campaign runs never entered the strict medians.
- **Pre-phase spend must survive to scoring** — the run's session dir is wiped when the agent starts;
  `recon-capture.py` copies it first. Verified: `rep 3` captured 20 steps, $0.044.
  The earlier failure was a slug bug (`---Users…` with three dashes instead of `--Users…`).
- **A stuck run is expensive.** One arm ran ~110 min against `cap-seconds = 2700`; the cap did fire in
  another run (`exit 124` at exactly 2700 s), so the anomaly is unexplained rather than general.
- **No retry on transport errors.** One `rep 8` attempt died on `TRANSPORT: DeepSeek API request
  failed` at turn 14 and produced a meaningless 0.33 hidden pass ratio.

## Parity target

| | `rep 3` measured | target |
| --- | --- | --- |
| turns | 139 | ~80 |
| cost | $0.314 | ~$0.22 |
| bash + MCP baseline | — | $0.187–0.245, 54–78 turns |

Reaching it depends on removing alternatives and pre-writing the bundles; it does not depend on the
model behaving differently, which three interventions have now shown it will not.
