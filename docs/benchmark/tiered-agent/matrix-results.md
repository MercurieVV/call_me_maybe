# Matrix results — B0 vs T2 / T2F (Sonnet parent), recon + Task 1

Run 2026-12-03, `scripts/bench-run.scala matrix`. Follows [`pilot-results.md`](pilot-results.md).
Gold revised (Q5 required hops WsHost:90, Interpreter:95, CanvasOps:88; Q7 accepts type-only or
type+companion counts); pilot runs re-scored. Stopped at the subscription five-hour guard (0.85).
Ledger $4.88 of $5.50 list-price equivalent.

## Sessions (recon + Task 1 in one resumed session)

| arm | rep | cost | parent ctx Σ | recon | Task 1 | wall |
|---|---:|---:|---:|---|---|---:|
| B0 | 1 | $0.825 | 2.06M | 8/8 | specs ok | 188 s |
| B0 | 2 | $0.797 | 2.06M | 7/8 (Q5) | specs ok | 201 s |
| B0 | 3 | $0.951 | 2.55M | 7/8 (Q5) | specs ok | 208 s |
| T2 | 1 | $0.529 | 0.71M | 7/8 (Q7) | specs ok | 420 s |
| T2 | 3 | $0.488 | 0.90M | 7/8 (Q5) | specs ok | 445 s |
| T2F | 2 | $0.531 | 0.69M | 7/8 (Q5) | specs ok | 494 s |
| T2F | 3 | $0.612 | 1.01M | 7/8 (Q5) | specs ok | 625 s |

| | B0 (n=3) | tiered T2+T2F (n=4) | Δ |
|---|---:|---:|---:|
| mean cost / session | $0.857 | $0.540 | **−37%** |
| range | 0.797–0.951 | 0.488–0.612 | no overlap |
| mean parent context Σ | 2.22M | 0.83M | **−63%** |
| mean parent context peak (Task 1) | 107K | 59K | −45% |
| mean wall-clock | 199 s | 496 s | **2.5×** |
| Haiku worker share of tiered cost | — | ≈ 11% | |

Quality equal: every Task 1 passes the hidden specs and all 843 tests; recon 7–8/8 in all arms,
the remaining miss is mostly Q5 (both arms).

## Findings

1. **Tiered setup is consistently cheaper (−37%) and keeps the main model's context ≈ 2.7× smaller.**
   Cheapest B0 session costs more than the dearest tiered one. Mechanism unchanged from the pilot:
   the parent sees digests, not tool output, and Task 1 inherits the small context.
2. **Price is latency.** 2.5× wall-clock, dominated by recon (≈ 370 s vs 84 s): Haiku turns plus
   ≈ 1.4 s bridge overhead per REPL eval.
3. **Fresh workers (T2F) did not pay off.** They removed the 100K Haiku tier (max worker prompt
   74K vs 117K), but T2 rep 3 stayed under 100K anyway, and T2F parents spent more turns
   coordinating (4–6 worker threads, also delegating in Task 1). T2F ≈ T2 in cost, slower.
4. **B1 (Claude Code Mode) could not be run headless.** With `CLAUDE_CODE_EXPERIMENTAL_CODE_MODE=1`
   the `REPL` tool is absent from `claude -p` init on Sonnet and Haiku (CLI 2.1.334, with and
   without user setting sources). Code-mode comparison stays the E1 model: same cost as the REPL
   chain, lower latency.
5. **n is small** (3 vs 4 sessions). Direction is clear (no range overlap), size estimate rough.

## Open

- B1 needs a harness where code mode starts headless (or interactive driving).
- Q5 still trips both arms; inspect which required hop is skipped before more reps.
- Latency: cut bridge overhead per eval, or let the worker batch more per call.
