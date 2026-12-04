# Phase 4: describe + hints, A/B on Haiku recon

Run 2026-12-03, `scripts/bench-run.scala run --arm T2 --phase recon --model haiku --cap-usd 0.1`, worker Haiku, parent Haiku.
A = skill before describe (`~/.skill-backups/scala-repl-codex-2026-12-03`), reps 1-4. B = current skill (describe, describeExt,
compile-error hints), reps 11-14. Interleaved A/B. Runs: `…/scratchpad/bench/p4`. Spend $0.29; ledger $5.17 of $6.10.
One A run (rep 4, first try) aborted on user stop, discarded, rerun.

| arm | rep | cost | worker req | REPL evals | failed | of which shell denials | not-a-member / not-found | describe calls | hints shown | recon | wall |
|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---|---:|
| A | 1 | $0.0319 | 21 | 0 | 0 | 4 | 0 / 0 | 0 | 0 | 7/8 (Q7) | 173 s |
| A | 2 | $0.0360 | 17 | 11 | 2 | 0 | 0 / 0 | 0 | 0 | 8/8 | 248 s |
| A | 3 | $0.0411 | 21 | 16 | 7 | 3 | 1 / 0 | 0 | 0 | 7/8 (Q5) | 191 s |
| A | 4 | $0.0364 | 24 | 21 | 6 | 0 | 0 / 1 | 0 | 0 | 6/8 (Q5,Q7) | 182 s |
| B | 11 | $0.0337 | 22 | 3 | 0 | 1 | 0 / 0 | 0 | 0 | 7/8 (Q7) | 171 s |
| B | 12 | $0.0367 | 25 | 22 | 7 | 4 | 2 / 0 | 2 | 2 | 7/8 (Q5) | 212 s |
| B | 13 | $0.0435 | 27 | 7 | 3 | 2 | 0 / 0 | 0 | 0 | 8/8 | 198 s |
| B | 14 | $0.0359 | 17 | 15 | 1 | 0 | 0 / 0 | 0 | 0 | 5/8 (Q5,Q7,Q8) | 202 s |

| | A (n=4) | B (n=4) |
|---|---:|---:|
| mean cost / run | $0.0363 | $0.0374 (+3%) |
| mean worker requests | 20.8 | 22.8 |
| REPL evals (total) | 48 | 47 |
| failed evals, excl. shell denials | 8 / 41 (19.5%) | 4 / 40 (10.0%) |
| not-a-member + not-found | 2 | 2 |
| `describe*` calls | 0 | 2 (one run) |
| failed evals that got a hint | 0 | 2 |
| recon correct (sum) | 28/32 | 27/32 |

Shell denials: Claude Code's shell checks rejecting a worker's Bash command
(`Contains brace with quote character`, `multiple operations … requires approval`, awk pipe). They count as failed
evaluations in `replEvals.failed` but are not REPL errors; seven per arm.

## Findings

1. **No measurable effect on cost or quality.** B costs +3% and scores 1 fewer recon point, both inside run-to-run noise
   (cost range A 0.032-0.041, B 0.034-0.044). Acceptance "fewer failed evaluations with no cost rise" is not shown at n=4.
2. **The target failure class is too rare to matter here.** Not-a-member / not-found: 2 per arm out of ~40 evals (≈5%,
   in line with the phase-0 census at 3.5%). describe was called in 1 of 4 B runs; both hints fired in that run, and the
   worker recovered in 1-2 evals in either arm.
3. **What fails instead:**
   - `semanticIndex.symbols()` / `occurrences()` called with no argument (E171 "missing argument"): 6 in A, 0 in B.
     That accounts for most of A's higher REPL failure rate. It is the only REPL difference, and it is not a describe
     hint, so it is more likely chance or the doc edits than the feature.
   - Bridge usage errors (`--generation is required`, usage text): 4 across arms.
   - The bridge refusing a direct `.scala` read: 2 in B.
   - Shell checks denying worker Bash: 14 across arms.
4. **REPL bypass.** In A1 and B11 the worker did most of the work with grep/cat/perl (0 and 3 REPL evals). describe cannot help
   a worker that does not open the REPL.

## Next levers (by count)

- Shell denials: steer workers to heredoc-only REPL calls, or allow those patterns in the benchmark profile.
- `semanticIndex` API misuse: an error hint for E171 on `semanticIndex.*` showing the method's real signature.
- Bridge usage errors: accept `continue` with no `--generation` (use the latest), or print a one-line fix.
- describe stays as is: it is cheap, it works when called, and it is rarely needed on this task set.

## Fixes applied 2026-12-03

- `hooks/approve-repl-heredoc.sh`: PreToolUse(Bash) hook that approves only `scala_repl_add init|continue … -- <<'X'` with
  nothing after the closing line. Checked live: a hook `allow` gets past "Contains brace with quote character". Wired into
  the bench hook for subagent calls, for both arms. Tests: `tests/approve-hook-tests.sh` (18 cases).
- `--generation` is optional (default: current; a stale explicit token is still refused). `continue` with no code gets a
  one-line fix instead of the usage text.
- E171 hint: `semanticIndex.symbols()` → "semanticIndex.symbols is a Map, not a method: () calls its apply. Drop the ()".
- Not covered: the Task 1 bench hook matcher is `Grep|Glob`, so in Task 1 Bash goes through the normal permission
  flow, without the approve hook.

## Rerun after the fixes (2026-12-04)

Same setup, reps A 5-8, B 15-18, interleaved. The approve hook is active for both arms, so the A/B difference is the skill
itself (describe, hints, optional generation); pre vs post shows the hook. Spend $0.28; ledger $5.46 of $6.10. One
prepare failure (mill compile, transient) was retried.

| arm | rep | cost | worker req | REPL evals | failed | shell denials | not-a-member / not-found | describe | hints | recon | wall |
|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---|---:|
| A | 5 | $0.0507 | 38 | 36 | 1 | 0 | 0 / 0 | 0 | 0 | 5/8 (Q5,Q7,Q8) | 273 s |
| A | 6 | $0.0240 | 15 | 10 | 3 | 0 | 0 / 0 | 0 | 0 | 6/8 (Q5,Q7) | 127 s |
| A | 7 | $0.0246 | 12 | 0 | 0 | 1 | 0 / 0 | 0 | 0 | 7/8 (Q7) | 117 s |
| A | 8 | $0.0427 | 32 | 22 | 8 | 1 | 0 / 1 | 0 | 0 | 7/8 (Q5) | 240 s |
| B | 15 | $0.0474 | 33 | 10 | 3 | 3 | 0 / 1 | 0 | 1 | 7/8 (Q7) | 266 s |
| B | 16 | $0.0306 | 14 | 12 | 2 | 0 | 0 / 0 | 2 | 1 | 7/8 (Q5) | 166 s |
| B | 17 | $0.0353 | 22 | 18 | 3 | 0 | 0 / 0 | 0 | 0 | 7/8 (Q7) | 193 s |
| B | 18 | $0.0265 | 15 | 6 | 1 | 0 | 0 / 0 | 0 | 0 | 7/8 (Q7) | 132 s |

B16's hint is the new E171 hint; the runner's hint counter did not know its format (fixed in `HintStartRe`).

| | A pre | B pre | A post | B post |
|---|---:|---:|---:|---:|
| mean cost / run | $0.0364 | $0.0375 | $0.0355 | $0.0349 |
| cost range | 0.032-0.041 | 0.034-0.044 | 0.024-0.051 | 0.027-0.047 |
| mean worker requests | 20.8 | 22.8 | 24.3 | 21.0 |
| shell denials (of them REPL calls) | 7 (3) | 7 (5) | 2 (0) | 3 (0) |
| failed evals excl. denials | 8/41 | 4/40 | 10/66 | 6/43 |
| `symbols()` / `occurrences()` E171 | 6 | 0 | 3 | 1 (hinted) |
| direct `.scala` read refused | 0 | 2 | 2 | 6 |
| recon correct | 28/32 | 27/32 | 25/32 | 28/32 |

### Findings

1. **The hook works.** REPL calls refused by the shell check went from 8 (in 3 of 8 runs) to 0. The 5 denials left are
   worker shell commands outside the REPL (grep/awk/find with pipes or `$(…)`), which the hook leaves to the normal flow on purpose.
2. **Cost: no clear change.** B post is 7% below B pre and 2% below A post, inside the run-to-run spread (ranges overlap
   fully). Quality is flat: recon 25-28/32 in every group, misses on Q5/Q7 as before.
3. **E171 hint fired once (B16)**; A8 hit the same error 3 times without it. Too few to measure recovery.
4. **New top REPL failure: the bridge refusing direct `.scala` reads** (8 post, 6 of them in B). Workers try `os.read` on
   sources; the refusal names `brief`/`bodyOf`, so it costs one eval each.
5. **REPL bypass persists**: A7 made 0 REPL evals (grep only), A5 and B15 33-38 worker requests with heavy shell use.

### Verdict

describe + hints + hook: correct, cheap, and no measurable cost or quality gain on this recon at n=4 per group. The
targeted failures are a few percent of evaluations; the variance between runs (2× in cost) comes from how much the worker
explores, not from REPL errors.

## Why the difference is small (analysis of the 16 runs)

- Cost follows worker requests: r = 0.90, about $0.0009 per request on top of about $0.015 fixed. Per run, output (half of
  it thinking) is 41% of cost, cache writes 39%, cache reads 21%. The parent is 15%.
- All turns that follow any failed tool call: 11% of worker cost. Not-a-member / not-found, the class describe and the hints
  target, is 6 of 209 REPL evals (3%), so the most they could save is about 1% of cost, against a run-to-run SD of 21%
  ($0.0077 on $0.036). Detecting 5% at that spread would need about 250 runs per arm.
- The recon questions are about project structure (definitions, references, call chains, counts). They are answered with
  index queries (`findSymbols`, `occurrencesOf`, `brief`), not by calling members of a project type, so "what can I call on
  this type" rarely comes up: describe was called in 2 of 8 B runs.
- What changes the request count is strategy: REPL-only workers or grep/cat/Read workers (85 grep, 34 Read, 23 cat/sed
  calls against 209 REPL evals over the 16 runs), and how long the worker keeps checking Q5/Q7. Neither depends on the skill
  version. The most expensive run, A5 (38 requests), used only the REPL.
