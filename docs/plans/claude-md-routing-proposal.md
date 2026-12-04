# Proposal: routing rule for ~/.claude/CLAUDE.md

Applied 2026-12-04 (kept the opening "Optional, not a default ... never force REPL usage" line; backup ~/.skill-backups/CLAUDE.md.pre-routing-20261204). Replaces the paragraphs of "## Data-gathering delegation (scala-repl-investigator)" in the global CLAUDE.md (keep the heading, the
"Keep one investigator per parent session" paragraph, and the lifecycle sentences as they are). Evidence: [typed-footprint-results.md](../benchmark/typed-footprint-results.md), round 4.

```text
## Data-gathering delegation (scala-repl-investigator)

Route first. If the question maps onto the typed SemanticDB queries (scala-repl skill, query-index.txt: members, enumCases, fields,
callersOf, callPath, refCounts, testsReferencing, subtypes, supertypes, whereIs), run them yourself with scala_repl_add in 1-3
evaluations; no worker. Round 4 (Haiku, 8 questions): parent-direct -53% cost vs a worker, same score; a worker with the index
preloaded -15%. `r.json` gives compact rows when a program reads them next.

Delegate to scala-repl-investigator for open-ended searches, many-step exploration, or when the output would be large. Give it the
question, absolute project root or data source, constraints, and the fields wanted back; specify the result, not the script.
Preload the query index in its prompt (adapters inline it) and tell it to skip status/help. It returns answers with path:line,
diagnostics and code as eval references ("code: eval #3-5"; the bridge saves each evaluation under .repl-session/), not pasted
Scala, and no recommendations or conclusions. The worker gathers evidence; the parent interprets and decides.

Keep one investigator per parent session and project root: retain its agent id and send related follow-ups with SendMessage,
including after it returns; no keepalive prompts. If it is unavailable, spawn a replacement that reattaches to the existing project
REPL. The parent owns the shared REPL lifecycle (scala_repl_add start/stop/new-session/index), builds, SemanticDB compiles, and
file changes; serialize work that shares REPL state. Do a trivial single lookup directly. When a request mixes retrieval and
judgment, delegate the retrieval and keep the judgment.
```
