# Delegate data gathering to a worker

Use a less expensive worker to fetch and prepare data, and keep analysis with
the parent agent. The parent specifies the information it needs; the worker
composes and executes predictable operations and returns evidence. This keeps
routine scripts and intermediate results out of the parent's context.

The delegation contract is independent of model provider, harness, operating
system, and installation paths. This project's implementation uses Scala CLI
and a persistent Scala REPL. Harness adapters and model selection are local
deployment choices.

## Reusable parts

| Part | Location | Purpose |
| --- | --- | --- |
| Routing rule | Copyable text below | Tell the parent when and how to delegate |
| Worker instructions | [GitHub agent](../../.github/agents/scala-repl-investigator.agent.md) | Define the read-only data worker |
| Codex adapter | [Codex agent](../../.codex/agents/scala-repl-investigator.toml) | Register the same worker with Codex |
| Claude Code adapter | [Claude agent](../../.claude/agents/scala-repl-investigator.md) | Register the same worker with Claude Code |
| dsh adapter | [Worker instructions](../../.agents/skills/scala-repl/investigator.md) | Prompt-spawned worker role for dsh `subagent` and other prompt-spawned agents |
| Scala workflow | [Scala REPL skill](../../.agents/skills/scala-repl/SKILL.md) | Runtime setup, API discovery, and text/semantic queries |

The worker loads the skill on demand. Do not inject the entire skill into every
parent session or every subagent at startup. Installing a discoverable skill
and a worker definition is separate from preloading their full instructions.

## Parent routing rule

Add this to the harness's global instructions for use across projects, or to
project instructions for a narrower scope. Adapt the worker name if needed.

```text
Typed queries first: if the question maps onto the typed queries (query-index.txt: members, enumCases, fields, callersOf,
callPath, refCounts, testsReferencing, subtypes, supertypes, whereIs), run them yourself with scala_repl_add in 1-3
evaluations; no worker. Round 4 (Haiku, 8 questions): parent-direct -53% cost vs worker, 8/8; worker with preloaded index -15%.
Delegate to the investigator for open-ended searches, many-step exploration, or output that would be large. The worker
gets the index preloaded and skips status/help.

Use scala-repl-investigator as the worker for routine, read-only data
gathering and preparation. Delegate work whose result can be specified as
facts, records, excerpts, or computed values, and whose execution mainly
involves fetching, searching, filtering, joining, counting, or chaining
predictable operations. The worker gathers evidence; the parent agent
interprets it, weighs alternatives, and makes decisions.

Give the worker the question, project root or data source, relevant constraints,
and the fields or evidence needed back. Specify the desired result rather than
writing the script or enumerating every intermediate step yourself. Let the
worker compose and run the Scala chain, keep intermediate data in its own
context, and return only the requested data with source locations, the code as
eval references (`code: eval #3-5`), and any errors or missing inputs. Request targeted excerpts instead of
dumping entire files or datasets. Do not ask the worker for recommendations
or conclusions.

Keep the worker and its REPL for the whole session and reset them only on purpose (see "Resets and handoff" in docs/user-stories/delegated-data-gathering.md).

Outside typed-query questions, delegate before fetching the same data yourself or loading the full Scala REPL
skill into the parent context. Maintain one investigator thread per parent session and project root. Retain its agent identifier and send related follow-up requests to that thread, including after it returns a result; let it remain idle between requests without keepalive prompts. If the thread is unavailable, create a replacement and reconnect it to the existing project REPL when possible. Preserve shared REPL state and serialize access; the parent owns runtime starts, resets, refreshes, and restarts. Perform a trivial single lookup directly when
delegation would cost more than it saves. Keep file changes, builds, indexing,
shared REPL lifecycle management, and operations beyond the worker's permitted
access with the parent. When a request mixes retrieval and judgment, delegate
the retrieval and retain the judgment.
```

## Typed queries and the worker

The worker adapters inline [`query-index.txt`](../../.agents/skills/scala-repl/query-index.txt) (14 lines; copy it again when the file changes);
harnesses that spawn from a prompt (`investigator.md`) put it in the spawn prompt. Hand-back is compact: answers with path:line, diagnostics,
and `code: eval #n` instead of pasted Scala, because the bridge saves each evaluation under `.repl-session/<session>.evals/<n>.scala`.
Rows can be returned as JSON with `.json`. Measurements: [typed footprint](../benchmark/typed-footprint-results.md).

## Worker requests and results

Provide the desired evidence, not a prewritten chain. For example:

```text
Root: <target project root>
Fetch: Markdown documents under docs that link to a missing local file.
Return: document path, one-based line number, literal link target, and resolved
local path. Ignore external URLs and fragment-only links. Cite the code as
eval references and list any unreadable files. Do not edit files or suggest repairs.
```

The worker may decide how to compose the lookup, but leaves the meaning of the
result to the parent. An empty result is evidence only within the searched
scope; missing inputs or failed operations must be returned explicitly.
Keep external fetches within the worker's available, authorized interfaces.
If the worker cannot access a source, the parent obtains it or supplies a
permitted interface; the worker does not invent a transport or request access
on the parent's behalf.

The parent owns runtime preparation. Before semantic queries, it ensures the
correct project's SemanticDB is available and current. It also handles builds,
indexing, and shared REPL restarts. Coordinate queries that share mutable REPL
state; avoid concurrent changes to that session. Retain the investigator thread for related requests in the same parent session
and project root, as described below.

## Reuse the worker and REPL

Maintain one investigator thread per parent session and project root. Keep its
agent identifier and send related follow-up requests to that thread, including
after it has returned a result. Let it remain idle between requests; do not
send keepalive prompts or keep a model turn running while waiting for work.
Use the harness's supported follow-up or resume mechanism rather than spawning
a new worker for each query.

These lifecycles are separate:

| Layer | Retained state | Reuse mechanism |
| --- | --- | --- |
| Investigator thread | Conversation, API discoveries, and previous requests | Follow up on the same agent identifier while the harness retains the thread |
| REPL process | Scala bindings, loaded libraries, and in-memory indexes | Attach to the live session for the same normalized project root |
| Prompt cache | Provider-side processing of a matching context prefix | Managed by the model service; a persistent thread does not guarantee a hit |

The current bridge identifies a session by the project root and uses a private
endpoint under `<project-root>/.repl-session/`. It does not use the parent
conversation ID or worker ID. A replacement investigator can therefore attach
to the same live REPL without inheriting the previous worker's conversation.
The harness or host may reclaim processes; cross-session process survival is
not guaranteed. See the [bridge](../../.agents/skills/scala-repl/repl-bridge.scala)
and [persistent REPL lifecycle](persistent-scala-cli-repl.md).

If the investigator thread is unavailable, the parent creates a replacement
with the same root and a small handoff describing the request, known APIs, and
any bindings it actually knows about. On first attachment, the worker checks
REPL status without starting or resetting it. It verifies needed bindings
rather than assuming the old conversation or variables are available.

If the REPL is unavailable, the worker reports this to the parent. The parent
owns starting, rebuilding, refreshing, or resetting the runtime. A restarted
REPL loses its in-memory bindings and index even if dependency or compilation
caches remain on disk. If restart diagnostics report lost definitions, the
worker reports that state loss and the parent coordinates reconstruction.

Serialize requests that share REPL state and avoid overlapping evaluations or
lifecycle changes from different workers. Ordinary data requests leave the
shared runtime running. After source changes or recompilation, the parent
decides when an index refresh or restart is required.

Across a new parent session, reuse the old worker only if the harness supports
it. Otherwise create a fresh worker and attempt attachment to the existing
root-scoped REPL. Conversation continuity, runtime continuity, and prompt-cache
reuse should each be checked separately. Retaining a thread can preserve a
reusable context prefix, but does not make historical input free or guarantee
lower billing. See the [prompt caching documentation](https://developers.openai.com/api/docs/guides/prompt-caching).

## Resets and handoff

Default: one worker and one REPL per parent session and project root, kept until a trigger below fires. The parent decides
every reset; the worker never resets itself or the REPL.

| Trigger | Reset | Parent action |
| --- | --- | --- |
| The `subagent_tokens` value in the worker's hand-back usage footer nears 100K (Haiku bills 5x above that prompt size) | worker only | handoff, then a new worker |
| Topic change: another module or question family | worker only, REPL kept | handoff, then a new worker |
| Code edited | none | `scala_repl_add index <repo> --force`, restart the REPL to reload the index, then ask the worker for `notes(prune = true)` |
| REPL broken or bindings stale or lost | REPL only (`stop`, `start`) | saved helpers reload at start; the worker verifies bindings and recreates what it needs |

Handoff before a worker reset. Send the worker:

```text
Handoff: save what is worth keeping (saveHelper for chains that worked and may repeat, note for located facts), then
reply with a 5-10 line digest only: helpers saved (name, purpose), notes added, open questions.
```

The new worker's first prompt carries that digest and the instruction to run `helpers()` and `notes()` before anything
else. Helpers and notes live in `<root>/.repl-session/` (private, not committed) and survive a worker reset, a REPL
restart and a new parent session. Saved helpers are code that runs at REPL start; only `saveHelper` writes them.

## Choose a model locally

The checked-in adapters do not name a model or reasoning setting. Select the
least expensive available model that reliably composes the required chains,
using the deployment's agent configuration. Without a local override, a
harness may inherit the parent's model; the template alone does not guarantee
cheaper execution.

Compare representative retrieval tasks at the available reasoning settings:
literal extraction, dependent lookups, joins, and missing-input handling.
Measure correct results and total cost, including parent instructions, worker
output, failed calls, and retries. Use a stronger setting when the extra
reliability costs less than repeated attempts. Make this choice per deployment
rather than embedding a provider's model name in the portable prompt.

## Install in another environment

1. Make the Scala CLI runtime, skill, and helper available through that
   environment's supported installation mechanism. Resolve dependency versions
   from the target project or explicit deployment configuration. The existing
   helper's version defaults are implementation defaults, not portable project
   requirements. Check the actual imports and helpers with the runtime's help
   command; a plain Scala session may need Java NIO instead of os-lib.
2. Register the worker with the harness. In a GitHub agent environment, use the
   GitHub agent file. In Codex, use the standalone TOML adapter in a supported
   project or personal agents directory. For another harness, transfer the
   worker instructions into its role format. Configure the cost-effective
   model locally.
3. Add the parent routing rule to the intended instruction scope. Resolve
   paths from the installed skill and supplied project root; do not copy
   machine-specific home directories or executable paths.
4. Remove only this skill's full-content startup injections if previously
   configured. Preserve unrelated startup hooks and policies. Keep the skill
   available for explicit or task-driven use.
5. Start a fresh session if required for agent discovery. Check that the
   harness recognizes the worker and accepts its locally chosen model.

Codex supports personal definitions under `~/.codex/agents/` and project
definitions under `.codex/agents/`; the supplied adapter contains the required
name, description, and developer instructions. Other harnesses have their own
registration and permission mechanisms. See the official
[Codex subagent documentation](https://learn.chatgpt.com/docs/agent-configuration/subagents).

## Optional shell guard

See the [Scala REPL setup guide](../scala-repl-setup.md) for the global
Codex and Claude Code configuration.

A harness pre-tool hook can enforce Scala transport by rejecting shell
commands except standalone calls to the configured Scala REPL helper. Keep
this policy separate from the startup-loading decision and worker routing.
It controls shell tool calls, not arbitrary code execution: Scala programs
can still perform the authorized filesystem and process operations they need.

Implement the adapter using the local harness's supported tool names, input
schema, and blocking response. Resolve the hook runner and helper at install
time. Hook infrastructure may launch a process, but scripting and data
preparation remain in Scala. No Python runtime or fixed interpreter path is
part of this portable pattern.

Allow a literal quoted Scala argument and a quoted heredoc as helper input.
Reject command chaining, pipes, redirects, background execution, shell
expansion, and commands appended after a heredoc terminator. Inspect the whole
command rather than allowing a prefix. Only admit wrappers such as a command
proxy when explicitly configured. Hook errors and timeouts may be nonblocking
in a particular harness, so test its actual failure behavior.

Return an actionable denial such as:

```text
Shell command blocked. Use the Scala REPL skill and the configured
scala_repl_add helper for scripting and deterministic data gathering.
Pass Scala as a literal quoted argument or a quoted heredoc, and select
the project root through the execution tool's working-directory setting.
```

Preserve existing hooks when adding the guard. Complete the harness's required
hook review or trust step, and verify behavior in a new session. In Codex,
shell interception uses PreToolUse; user hooks require trust through /hooks.
See the official [Codex hook documentation](https://learn.chatgpt.com/docs/hooks).

## Verify the deployment

- A new parent session receives the routing rule without the skill's full
  contents being injected at startup.
- A bounded data request invokes the intended worker and locally selected
  model; the parent does not fetch the same data first.
- The worker returns requested data, locations, code as eval references (`.repl-session/<session>.evals/<n>.scala`), and diagnostics,
  leaving interpretation to the parent. It performs no source/data edits.
- A missing index, inaccessible source, or execution failure produces an
  explicit report without an unauthorized repair.
- Follow-up requests target the same investigator identifier without keepalive
  prompts. A replacement worker can attach to the same live root-scoped REPL.
- Missing runtimes and lost definitions are reported to the parent; workers do
  not silently rebuild or restart shared state.
- If a guard is enabled, direct helper calls and literal heredocs pass;
  ordinary commands and shell-composition attempts are blocked.

Verify registration and execution separately: valid configuration files do
not establish that a harness launched the intended worker or used a cheaper
model. Record those checks for each environment where this pattern is applied.
