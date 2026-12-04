# Why the skill arm looked worse: a causal read of the campaign transcripts

Companion to [`long-horizon-results.md`](long-horizon-results.md). That document reports
the numbers; this one explains them from the stored traces. Reproduce with
`scala-cli run scripts/skill-engagement.scala --`.

**Headline: the campaign never measured programmatic tool calling at all.** In all 7
treatment runs the skill's bridge was **never executed**: skill files were merely
listed or read in some runs, and 5 runs never touched the skill's files either. The
arms therefore differed by a directory being present, not by a chaining workflow.
(An earlier version of this document reported 1 of 7 — that was itself a false
positive from `stat` commands naming `repl-bridge.scala`; see §1.)

## 1. Engagement: the treatment was inert

| run | bridge EXECUTED | calls whose arguments mention `scala-repl` |
|---|---|---|
| labels-ms-skill-1 | 0 | 2 (`stat` on the skill's files) |
| labels-ms-skill-2 | 0 | 0 |
| multi-select-ms-skill-1 | 0 | 1 |
| multi-select-ms-skill-2 | 0 | 0 |
| restore-selection-ms-skill-1 | 0 | 0 |
| restore-selection-ms-skill-2 | 0 | 0 |

Mentions of `repl-bridge` in the traces are not usage: they come from `stat`/`ls`
listings of the skill directory and from semantic queries reporting unresolved
references inside the skill's own scripts. Only a bash command that *runs* the bridge
counts; `scripts/skill-engagement.scala` now requires an actual
`scala-cli run …repl-bridge.scala` or `scala_repl_add` and excludes inspection
commands.

**Consequence:** any statement of the form "the skill costs 39% more" is
unsupported — the skill was never invoked in the arm that supposedly had it.

## 2. Where the extra output tokens actually went: subagents

`score.json` sums subagent sessions into the run's totals (`Dsh.withDelegated`), and
`signals.jsonl` attributes that share under `delegated`:

| run | subagent input | subagent output | subagent cost | share of run cost |
|---|---:|---:|---:|---:|
| restore-selection-ms-skill-2 (timeout) | 238,304 | **170,480** | **$0.359** | **57% of $0.634** |
| restore-selection-ms-skill-1 | 85,609 | 55,722 | $0.101 | 13% of $0.789 |
| multi-select-ms-plain-9 (pilot) | 163,492 | 38,826 | $0.115 | 27% of $0.426 |
| all other campaign runs | 0 | 0 | $0 | 0% |

The treatment arm's output-token median for `restore-selection` was 231,714 against
145,878 — and 170,480 of the 231,714 comes from subagents in a single run. Strip
delegated spend and the per-task output gap largely disappears. **This is not a skill
cost; it is the cost of an agent deciding to launch verification subagents.**

## 3. The "freezes" were self-imposed verification, not hangs

Three single tool calls exceeded 120s, all in the two `restore-selection` skill runs:

| run | step | duration | what the single call was |
|---|---:|---:|---|
| restore-selection-ms-skill-2 | 74 | **536s** | `scala-cli run scripts/check-page-wiring.scala --server=false` — a script the agent itself wrote; cold compile of a fresh Scala CLI project |
| restore-selection-ms-skill-2 | 83 | **754s** | `subagent` — "Independent verification lane" |
| restore-selection-ms-skill-1 | 138 | 362s | `subagent` — "Quick selection review" |

Neither is a hang, a lock, or a REPL stall. Each is one long-running call the agent
chose to make. The timeout run's final six calls read like a verification tail:

```
96  mill viewer.common.reformat …
97  mill prePush …
98  mill __.semanticDbDataDetailed …
99  mill prePush …                      ← the same gate, run twice
100 scala-cli run scripts/check-page-wiring.scala   (536s)
101 subagent  Re-verify independent lane             (754s) ← killed by the 45-min cap
```

So the timeout was caused by spending the last ~21 minutes re-running the project gate
and then two layers of self-verification — after the implementation was already in
place. The cap did its job; the arm simply did more work than the cap allowed.

## 4. Turn shape: more work, not more chaining

Medians per task and arm:

| task | arm | repl execs | steps | bash | mcp | edits | subagent calls | output tok | cost |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| labels | plain | 0 | 67 | 25 | 25.5 | 3 | 0 | 37,506 | 0.10 |
| labels | skill | 2 | 66 | 34 | 26.5 | 5.5 | 0 | 38,648 | 0.10 |
| multi-select | plain | 0 | 78 | 44 | 37 | 10 | 0 | 51,236 | 0.20 |
| multi-select | skill | 0 | 99 | 59 | 50 | 7 | 0 | 64,827 | 0.30 |
| restore-selection | plain | 0 | 166 | 82 | 123 | 9 | 0 | 145,878 | 0.60 |
| restore-selection | skill | 0 | 158 | 88 | 86 | 6.5 | 2 | 231,714 | 0.70 |

Two different stories, neither of them chaining:

- **`labels`** is the only task where the bridge ran. Cost is flat (0.10 vs 0.10) and
  output is flat (38.6k vs 37.5k) — the arm that used the skill twice was *the same
  price*, not more expensive.
- **`multi-select`** never ran the bridge, yet took 99 steps vs 78 and made 50 MCP
  calls vs 37. That is more exploring and more verifying, incidental to the skill.
- **`restore-selection`** has fewer steps in the skill arm (158 vs 166) and *fewer* MCP
  calls (86 vs 123), but 2 subagent calls that add 170k output in one run — and that is
  the entire cost difference.

Per-step reasoning was slightly *lower* in the treatment arm (1,357 vs 1,603 chars),
so the model was not thinking harder per turn; it was taking more turns, and in the
big task delegating them.

## 5. What this changes about the earlier verdict

The results document's mechanical verdict stands — the pre-registered rule counts a
timeout against the arm, and the skill arm timed out. But the causal claim must be
narrowed:

- **Not supported by this campaign:** "chaining is more expensive than serial calls."
  The bridge ran in 1 of 7 treatment runs, twice, on the cheapest task, at equal cost.
- **Supported by this campaign:** the treatment configuration did not induce the
  workflow. Availability is not engagement. An agent with the skill installed ignores
  it on these tasks unless something forces the choice.
- **Supported by this campaign:** subagent verification is the dominant hidden cost in
  long runs — 57% of one run's bill, and the direct cause of the timeout — and the
  harness attributes it to the run without surfacing it in the arm comparison.

## 6. What a valid version of this experiment needs

1. **Force the contrast.** Either instruct the treatment arm explicitly to use the
   skill's bridge for every Scala question, or make the baseline's semantic tools
   unavailable so chaining is the only route. Otherwise the arms are "instructions
   lying around" vs "no instructions", which is what this campaign measured.
2. **Separate delegated spend in the comparison.** Report `delegated` per arm, and
   decide in advance whether subagent tokens count toward the arm's cost. They are
   behaviour, not tooling — but they are billed.
3. **Cap the verification tail.** A policy like "one `prePush`, no self-authored
   verification scripts, one subagent maximum" would have saved the timeout without
   changing what was implemented.
4. **Pick tasks where chaining is unavoidable.** Three or more dependent lookups per
   decision, in a codebase where a text read is expensive. None of these three tasks
   forces that.

## 7. Follow-up: what actually blocks engagement (MCP-off pilot)

A dedicated arm was built for this: `agents.dsh-nomcp` sets no `scalasemantic-command`,
so the harness never writes the launcher that the profile's MCP row executes, and
`allowed-mcp = []` makes any MCP use an environment leak. Pilot on `multi-select`
(rep 9, cap 45 min):

| variant | solved | cost | wall | turns | MCP calls | bridge executions | `# semantic-fallback` reads |
|---|---|---:|---:|---:|---:|---:|---:|
| plain, MCP on | yes | $0.426 | 1113s | 129 | many | 0 | 0 |
| skill, MCP on | yes | $0.242 | 970s | 97 | many | 0 | 0 |
| **skill, MCP off** | **yes** | **$0.204** | 1226s | 92 | **0** | **0** | **21** |

The MCP row is genuinely gone (zero `mcp__` calls, launcher absent), the task still
solves, and the run is the cheapest of the three — **but the skill is still not used**.
The agent loaded it (the `skill` tool ran 4 times, including `scala-repl`), probed for
`scala_repl_add` and `scalasemantic-mcp`, then did its Scala reading with `bash` +
`grep` carrying the guard's `# semantic-fallback:` marker, 21 times.

**MCP-off alone is not a forcing function.** The target repo's own `semantic-guard`
publishes an escape hatch, and text search is cheaper than starting a REPL. Removing
the expensive tool made the run cheaper; it did not make chaining the path of least
resistance. What it did prove is that the skill is *discoverable* — the gap is
ergonomics, not description.

Three further levers, in the order the traces support:

1. **Close the escape hatch for the treatment only.** With `# semantic-fallback`
   unavailable, the routes to a `.scala` source are MCP (off) or the REPL. This is the
   single change most likely to produce actual chaining.
2. **Pre-stage a warm REPL.** The agent checked for `scala_repl_add` /
   `scalasemantic-mcp` and backed off; a cold `scala-cli run` per evaluation is exactly
   the 536s stall seen earlier. A setup step that starts the bridge once — plus a
   one-line "the session is already running" note — removes that friction.
3. **Cap the verification tail** (§6.3): one `prePush`, no self-authored verification
   scripts, at most one subagent. This is what turned a finished implementation into a
   45-minute timeout.
