# E1 — mechanism replay: results

Run 2026-12-03 with `scripts/e1-replay.scala` (3 repetitions; medians for latency). No LLM, $0.
Target: graph-explorer `8de661c`, the questions and gold answers in
[`recon-8de661c.json`](recon-8de661c.json). Raw rows: [`e1-results.json`](e1-results.json).
Protocol: [`../tiered-agent-protocol.md`](../tiered-agent-protocol.md) §4.

## What was measured

Each of the 8 recon questions was answered by a scripted call sequence on four surfaces:

- **mcp-serial**: one scala-semantic MCP call per agent turn (the bash + MCP baseline).
- **bash-text**: one `grep` / `sed` / `cat` per turn.
- **repl-chain**: one or two Scala evaluations per question in a warm persistent REPL bridge,
  with 5 helper functions defined once at session start (622 chars).
- **code-mode** (modelled, not executed as JS): the authored JS text, one script per question,
  the same MCP calls as mcp-serial, and repl-chain's printed answer as its output.

Per surface: round trips, characters the model writes (*authored*), characters returned into the
caller's context (*returned*), coverage of the gold facts in what was returned, latency, and a
Sonnet 5.5 cost for the caller, using §2 prices. Cost = per round trip, re-reading the context plus
150 output tokens; authored text priced as output; returned text written to the cache once, then
re-read on each remaining turn. Tokens ≈ chars / 3.5. Three scenarios: context 50K with 0 or 20
remaining turns, and context 150K with 100 remaining turns.

## Totals over the 8 questions

| surface | round trips | authored chars | returned chars | mean coverage | latency | $ 50K / 0 | $ 50K / 20 | $ 150K / 100 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| mcp-serial | 31 | 2,409 | 57,290 | 0.99 | 3.7 s | $0.249 | $0.282 | $0.723 |
| bash-text | 18 | 1,486 | 32,263 | 0.85 | 1.3 s | $0.144 | $0.163 | $0.416 |
| code-mode | 8 | 2,420 | 4,333 | 1.00 | 3.7 s | $0.062 | $0.065 | $0.154 |
| repl-chain | 9 | 1,710 | 4,333 | 1.00 | 13.1 s | $0.067 | $0.069 | $0.169 |

## Cost per question (50K context, 20 remaining turns)

| question | mcp-serial | bash-text | code-mode | repl-chain |
|---|---:|---:|---:|---:|
| Q1 d1 | $0.015 | $0.014 | $0.007 | $0.007 |
| Q2 d1 | $0.014 | $0.017 | $0.007 | $0.007 |
| Q3 d2 | $0.028 | $0.014 | $0.007 | $0.007 |
| Q4 d2 | $0.030 | $0.018 | $0.008 | $0.007 |
| Q5 d5+ | $0.092 | $0.060 | $0.009 | $0.016 |
| Q6 d3 | $0.021 | $0.008 | $0.008 | $0.007 |
| Q7 bulk | $0.028 | $0.022 | $0.008 | $0.007 |
| Q8 bulk d5+ | $0.054 | $0.010 | $0.010 | $0.010 |

## Coverage of gold facts in the returned text

| q | mcp-serial | bash-text | code-mode | repl-chain |
|---|---:|---:|---:|---:|
| Q1 | 1.00 | 1.00 | 1.00 | 1.00 |
| Q2 | 0.95 | 1.00 | 1.00 | 1.00 |
| Q3 | 1.00 | 1.00 | 1.00 | 1.00 |
| Q4 | 1.00 | 1.00 | 1.00 | 1.00 |
| Q5 | 1.00 | 0.78 | 1.00 | 1.00 |
| Q6 | 1.00 | 1.00 | 1.00 | 1.00 |
| Q7 | 1.00 | 0.00 | 1.00 | 1.00 |
| Q8 | 1.00 | 1.00 | 1.00 | 1.00 |

Coverage asks whether the facts are present, not whether the caller would assemble them correctly.
It accepts 0-based line numbers too (see finding 4). Raw text can contain every fact and still
need the model to aggregate it: Q7 on bash-text returns 11.9K chars of `Span` text matches and no
counts.

## Findings

1. **Chaining cuts the caller's cost ≈ 4× against serial MCP and ≈ 2.3× against bash**, at equal or
   better coverage. The saving comes from round trips (31 → 8–9) and from returned text
   (57K → 4.3K chars, 13×). It grows with depth: d1 questions save ≈ 2×, the d5+ chain (Q5) ≈ 6–10×,
   the bulk set (Q8) ≈ 5×.
2. **Scala REPL and code mode cost the same; the REPL is ≈ 3.5× slower.** Both return the same
   distilled answer in the same number of turns. The REPL took 13.1 s in total against 3.7 s for the
   MCP calls code mode would make: ≈ 1.4 s per evaluation in bridge overhead (process start and
   compiling the snippet). The index itself loads once in ≈ 2.2 s. **E1 shows a benefit of
   chaining, not of Scala.** Any Scala-specific advantage has to come from state reuse (E2c) or from
   queries MCP cannot express.
3. **The modelled chains are idealized.** Their snippets were written knowing the answer shape. A
   real agent needs discovery turns and pays for compile errors. Those costs belong to E2, and they
   shrink the 4× from finding 1.
4. **The MCP reports 0-based line numbers.** `find_usages` positions and `document_outline` lines
   are one less than the source line (checked against the files). An agent that quotes them as
   `file:line` is off by one. The first gold file inherited this error. It is now corrected and
   records the revision.
5. **`class_hierarchy` omits singleton enum cases.** `Command` has 22 cases; MCP lists 21, without
   `Dismiss`. Gold Q2 is corrected; mcp-serial scores 0.95 on it.
6. **The in-process index holds duplicate occurrences.** It loads one `.semanticdb` copy per Mill
   output directory (4 copies of `Marks.scala`). Raw `occurrencesOf` counts were 2–4× too high
   (Q7: 8 instead of 2). The E1 helper de-duplicates; the skill's `usagesOf` in `repl-init.scala`
   does not and has the same error.
7. **Bash is fast and cheap per call but incomplete.** 0.85 mean coverage: no aggregation (Q7), no
   enclosing method for the d5+ chain (Q5, 0.78), and text matches over-match (`Span` in comments
   and in other identifiers).

## Consequence for the protocol

Headroom exists: chaining is worth ≈ $0.027 per question at 50K context, against $0.035 for
serial MCP. That is enough to run the smoke test and the E2c pilot. E1 does not support a
REPL-over-code-mode claim on cost. The pilot should compare T2 with B0 **and** report B1
(code mode) where the budget allows, since code mode reached the same numbers here at lower latency.
Fix findings 4 and 6 before any agent run; both would corrupt answers silently.
