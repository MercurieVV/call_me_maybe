---
name: scala-repl
description: Use Scala REPL programs for deterministic multi-step automation across domains; includes project-aware SemanticDB and ScalaSemantic workflows.
---

# Programmatic automation with Scala REPL

Use this skill for deterministic automation in any domain—not only SemanticDB
or ScalaSemantic. **The Scala REPL is the default runtime for automation.**
When a task involves scripting, data processing, repeated commands, or
chaining predictable steps, put that logic in a REPL program/eval instead of
running it as Bash, Python, or another helper script. Keep intermediate
values in the REPL and print only the compact result the LLM needs; this
avoids separate tool round-trips and LLM turns for deterministic substeps.

Use Bash as thin transport to start/control the bridge or invoke it with
`scala_repl_add`; do not put automation logic in Bash pipelines or scripts
when the REPL can perform it. Likewise, do not reach for Python or another
script runtime for glue, transformations, or orchestration by default. Use
external commands only for operations that genuinely require OS-specific
behavior or a tool with no usable Scala interface, and keep the rest of the
workflow in Scala where practical.

This bridge runs Scala code and cannot call MCP tools directly. Call tools
through their supported agent interfaces; use the REPL for deterministic
computation over available local data or supported libraries, and do not
handcraft MCP/JSON-RPC requests as a workaround. The SemanticDB and
ScalaSemantic workflows below are domain-specific examples of the broader
automation pattern. Keep the LLM in the loop for judgment, user choices, or
decisions that genuinely depend on interpreting intermediate results.

## Session setup and workflow

1. Read project instructions; identify the target root, module, and build.
   Resolve this skill's absolute directory from its loaded path as `SKILL_DIR`.
   Run REPL commands from the target root and reference scripts through it.
2. Use direct core access for local compiled SemanticDB and MCP tools for
   server capabilities. The bridge cannot call MCP; make remote calls directly
   and use Scala for local computation. Do not substitute the server's `batch`
   tool for custom REPL logic.
3. Check SemanticDB freshness; compile only when sources changed or the index
   is missing/stale.
4. Align the MCP root and REPL `semanticProjectRoot` with the SemanticDB root
   containing the target module(s); compile every module whose SemanticDB you
   need. Confirm and restore the MCP root when switching. The bridge takes its
   root from its startup directory, so run one bridge per target root and pass
   explicit roots to CLI tools.

## Text and Markdown files

Use available `os` helpers for UTF-8 text: `os.read(path)`,
`os.read.lines(path)`, `os.write(path, text)` for a new file, and
`os.write.over(path, text)` for an existing file. Resolve paths from the target
project root (`os.pwd`). In a plain Scala session without os-lib, use
`java.nio.file.Files` instead. Check runtime help before assuming helpers exist.
Use `searchText(...)` when available; its cached corpus may be stale after
edits, so reread changed files directly.

For Markdown navigation, the preload provides `mdFiles`, `mdDocument`,
`mdHeadings`, `mdSearchHeadings`, `mdFindHeader`, `mdLinks`,
`mdResolveLocalLink`, and `mdExcerpt`. A document supports chained queries:
`mdDocument(path).findHeader(title)` returns an
`Option[MarkdownNavigation.Section]` with an exact, case-insensitive title
match; `findHeaders(regex)` returns all matching sections.
Sections expose their heading, raw Markdown `text`/`getText`, links, parent, and
descendants. Their text starts at the heading and ends before the next heading
at the same or a higher level. Headings and links include source line numbers;
heading/link discovery excludes code fences and YAML frontmatter.
`mdResolveLocalLink` returns a normalized repo-relative path for a local
destination, but does not check whether that path exists. `mdExcerpt` returns a
trimmed text preview (or a named section), not a generated summary. See
`scala_repl_add help` for signatures and examples. `mdDocument` reads the
selected file fresh; `mdFiles` and corpus-backed text searches can be stale.
These helpers cover common Markdown syntax, not the full CommonMark
specification.

For Markdown writes, use `mdCreate(path, content)` to create a new `.md` file
or `mdReplaceUnique(path, anchor, replacement)` to replace a non-empty literal
anchor that occurs exactly once. Both accept only project-relative Markdown
paths contained within the project root and return
`Either[String, MarkdownNavigation.Document]`; inspect failures before
continuing. `mdCreate` requires an existing parent directory and never
overwrites. Successful writes return a fresh document, but do not refresh the
cached `corpus`.

To edit through a section, `section.replaceText(body)` creates an immutable,
staged edit; call `.save()` to write it. This replaces only the body before the
first nested heading, preserving the selected heading and all nested sections.
Saving checks that the file has not changed since `mdDocument` read it.

```scala
println(mdCreate("docs/new.md", "# New page\n").map(_.path))
println(mdReplaceUnique("README.md", "## Old heading", "## New heading").map(_.path))
val saved = mdDocument("docs/guide.md")
  .findHeader("Install")
  .toRight("Heading not found")
  .flatMap(_.replaceText("Updated installation instructions.").save())
println(saved.map(_.path))
```

Preserve frontmatter, fenced code, relative links, line endings, and the final
newline. Use literal replacements for small edits; use a Markdown parser for
structural changes. Print relevant lines or a compact diff, rather than entire
large files. File edits belong to the parent or an authorized editing worker;
the read-only investigator only gathers data.

## Example: ScalaSemantic API discovery

For an unfamiliar Scala API, use the active ScalaSemantic tool catalog and
resolve real signatures before writing code:

1. Treat the active catalog as authoritative for tool names and request
   arguments. Use `output_schema(tool = "...")` only when you need the response
   shape.
2. Resolve names with `find_symbol`, then pass the exact returned symbol to
   `method_signature(detailed = true)`. Inspect only needed types with
   `members` or `symbol_source`; verify lookup results before using them.
3. `method_signature` may omit source-level defaults. Inspect the definition
   when default values or other source details matter.

For example, to discover `SemanticIndex`'s API, first resolve the type:

```text
find_symbol(query = "SemanticIndex", exact = true, kind = "CLASS")
```

Then use the exact `symbol` returned by that call:

```text
method_signature(symbol = "<returned symbol>", detailed = true)
members(symbol = "<returned symbol>", include = ["declared"], detailed = true)
```

Note: scala-semantic MCP reports 0-based line numbers in `uri:line:col` positions and in
`document_outline`; add 1 before quoting a line to a user or editing by line. Also,
`semanticIndex.occurrencesOf` may contain duplicates on Mill projects (one SemanticDB copy per
output dir); the preloaded helpers (`usagesOf`, `brief`, `bodyOf`) de-duplicate them.

MCP tool schemas describe only those tools, not the Scala library. Use
`scalasemantic-core` only as Scala code in the REPL—never through handcrafted
JSON/JSON-RPC or the `scalasemantic-mcp` server/CLI. Loading this skill does not
execute scripts or automatically call tools.

## Example: Direct ScalaSemantic core access

For local compiled SemanticDB, import `io.github.mercurievv::scalasemantic-core`
and use `SemanticIndex` from the REPL.

1. Compile the relevant module with SemanticDB enabled. This repository uses
   `mill app.compile`; for other projects, inspect the build:
   - Mill: compile the needed module with SemanticDB enabled.
   - sbt: compile the project with its SemanticDB plugin/settings.
   - Scala CLI: use `compile --semanticdb --sourceroot <project-root>` and add
     `--test` when test sources matter.
2. Resolve `SCALA_VERSION` from the target project's build and
   `CORE_VERSION` from the active ScalaSemantic server release/configuration.
   Convert a release such as `v0.9.1` to its Maven artifact version `0.9.1`.
   In this repository the values are Scala `3.8.4` and core `0.9.1`; do not
   reuse them for another project without checking its configuration. If the
   matching core release cannot be established, do not guess.
3. Start the REPL from the project root, replacing the placeholders:

   ```sh
   SKILL_DIR="/absolute/path/to/scala-repl"
   SCALA_VERSION="<target project's Scala version>"
   CORE_VERSION="<matching ScalaSemantic Maven version>"
   scala-cli repl --scala "$SCALA_VERSION" \
     --dep "io.github.mercurievv::scalasemantic-core:$CORE_VERSION" \
     --repl-init-script-file "$SKILL_DIR/repl-init.scala"
   ```

`repl-init.scala` sets `semanticProjectRoot` from the working directory and
loads `semanticIndex` lazily. Query it with ordinary Scala collections, for
example:

```scala
semanticIndex.symbols.valuesIterator
  .filter(_.displayName.contains("Inspect"))
  .map(info => (info.displayName, info.symbol, info.kind))
  .toVector

semanticIndex.occurrencesOf("app/SomeType#")
semanticIndex.info("app/SomeType#")
semanticIndex.ownerChain("app/SomeType#")
```

Resolve symbols from `semanticIndex.symbols` rather than guessing strings.
`SemanticIndex` exposes documents, symbols, and occurrences—not higher-level
MCP analysis tools.

Before each REPL eval, check whether the requested local results form a
deterministic dependency chain. If several `SemanticIndex` calls use the same
symbol, resolve it and compute all requested results in one Scala expression,
printing a small tuple instead of sending the symbol back to the LLM for
follow-up evals. For multiple symbols, resolve them in one collection
expression and map each to its needed results.

The bridge accepts normally formatted multi-line code and filters automatic
REPL echoes of expression results and top-level definitions. It returns
explicit program output (such as `println`) and diagnostics; bare expressions
produce no output, so print only the compact result the LLM needs. For example,
replace `targetMethod` with the requested name:

```scala
val result = semanticIndex.symbols.valuesIterator
  .find(i => i.displayName == "targetMethod" && i.kind.toString == "METHOD")
  .map(i =>
    (
      i.symbol,
      semanticIndex.info(i.symbol).map(_.displayName),
      semanticIndex.ownerChain(i.symbol),
      semanticIndex.occurrencesOf(i.symbol).size
    )
  )
println(result)
```

Use separate evals only when the next query depends on an LLM decision after
inspecting an earlier result, or when combining results would be unwieldy. This
is Scala composition inside the REPL, not the MCP `batch` tool.

## REPL automation

Use the project's `./scala_repl_add` launcher. Start the default session once. The project root and session name select the JVM. `--generation` is optional: without it a call runs against the current generation (the `--require` check still catches lost bindings); pass the token from `start` or `status` when a call must fail if the REPL restarted meanwhile.

```sh
./scala_repl_add start
./scala_repl_add status
./scala_repl_add init --generation GENERATION --publish 'saved:Int:input to the next step' -- <<'SCALA'
val saved = 40
SCALA

./scala_repl_add continue --require saved -- <<'SCALA'
println(saved + 2)
SCALA
```

Replace `GENERATION` with the returned token, or leave `--generation` out. Use `init` for the first evaluation of an empty generation. For each later evaluation, use `continue` and name the bindings it reads. Repeat `--require` for several bindings. Add `--publish NAME[:TYPE[:PURPOSE]]` to register new bindings for the next call. The optional type and purpose are descriptive. The bridge checks that each published name resolves in Scala. Output goes to stdout and the session, generation and binding manifest go to stderr.

Each call is one harness turn, so a chain of one-statement calls pays a turn per statement. Compose a whole stage into a single `continue`: several statements, the loop, the subprocess calls and the final `println` that reduces them. Keep bulky intermediate values in session `val`s and publish only the bindings the next stage reads, so the reply carries the distilled result instead of the working set.

```sh
./scala_repl_add continue --generation GENERATION --require saved --publish 'total:Long:sum over the hits' -- <<'SCALA'
val hits = os.walk(os.pwd).filter(_.ext == "scala")
val total = hits.map(p => os.read.lines(p).count(_.contains("saved"))).sum
println(s"${hits.size} files, $total hits")
SCALA
```

## Code questions: answer-shaped queries first

For a question about Scala symbols, call the typed SemanticDB queries instead of text search or file reads. Each prints one
short line per item with a repo-relative `path:line`, never source text, and a "+N more: <exact next call>" footer when capped:
`members(name)`, `enumCases(name)`, `fields(name)`, `callersOf(name, depth, scope)` (enclosing method from SemanticDB ranges),
`callPath(from, to)`, `refCounts(name)` (module, main/test, type vs companion refs), `testsReferencing(names*)`,
`subtypes`/`supertypes`, `whereIs`. A name is short, `Owner.member`, qualified or a full SemanticDB symbol; an ambiguous
one returns a one-line candidate list. Results are `Qr[A]` (an immutable Seq): `.main`, `.test`, `.byModule`, `.map`, `.size`.
Several queries fit one evaluation. `r.json` prints the rows as one compact JSON array (`at` = "path:line"; `r.all.json` for every row). Every evaluation is saved as `.repl-session/<session>.evals/<n>.scala` (n = `eval` in the stderr footer): cite `eval #n`, do not re-paste code.

Markdown and builds have typed rows too (`help mdbuild`): `mdOutline`, `mdSection`, `mdRecent`, `mdFind`, `mdLinksTo` replace cat/grep/tail on `.md` files, and `compile(module)`, `test(module, only)`, `testsOf(module)` replace raw `mill` output (counts, `path:line` errors, failed tests with the first assertion line; background, never blocks, "still running" = call again).

**Routing.** Typed queries first: if the question maps onto the typed queries (query-index.txt: members, enumCases, fields, callersOf, callPath, refCounts, testsReferencing, subtypes, supertypes, whereIs), run them yourself with scala_repl_add in 1-3 evaluations; no worker. Round 4 (Haiku, 8 questions): parent-direct -53% cost vs worker, 8/8; worker with preloaded index -15%. Delegate to the investigator for open-ended searches, many-step exploration, or output that would be large. The worker gets the index preloaded and skips status/help.

`scala_repl_add help` prints a short index; `help <topic>` (queries, describe, text, markdown,
shell, knowledge, preloaded, tools, all) prints the details. Code: `queries.scala`; tests: `scala-cli run .agents/skills/scala-repl/tests/QueryTests.scala`.

## Read in the widest useful slice

A direct read of a `.scala` source inside an evaluation is refused by the bridge: `os.read`, `os.walk`, `show`,
`srcs` or `corpus` on a Scala path returns an error that lists the semantic alternatives below. Non-Scala
files stay readable. The reason is measured: in one benchmark run 22 of 45 evaluations hand-read a `.scala`
file, so a file or a guessed line range arrived in pieces at one turn per piece.

An extra evaluation costs about as much as a whole annotated file, so a thin print that needs a follow-up
costs more than a broader read that answers the question once. Go widest-first:

- `brief(regex, limit)` — every matching declaration with its definition file and line, its source line, its
  owner and its usage count. One call maps a whole API surface (`brief("CanvasOps")` returned 11 members in
  2.3 KB) and tells you which symbols matter by `uses=`.
- `bodyOf("Owner.name")` — one declaration's source, numbered and cut at the end of its block. Use after
  `brief` has chosen the target: 4 KB for a large method, against 13 KB for its whole file.
- `describe("Marks")` — the callable members of a project class, trait or object as one signature per line, 20 per
  page; the footer carries the exact next call (`describe("Marks", page = 2)`). Narrow with `filter = "regex"` (member
  name) or `filter = ":Option"` (return type). `describeSym("pkg/Marks.")` takes an exact symbol, `describe(value)` a
  value's class. Library types work the same way (from TASTy on the REPL classpath, Java reflection as fallback):
  `describe("os.Path")`, `describe("(String, Int)")`, `describe("Vector[Int]")` (type arguments fill the parameters),
  `describe(someValue)` (the public API type above the runtime class, e.g. Vector, not Vector1). Short names try
  scala, collection, util, java.lang, os, semanticdb in that order; the header shows the full name. The first
  library lookup builds the classpath index (about 1 s), later ones take milliseconds. A compile error "value x is not
  a member of T" or "Not found: x" already ends with the nearest real members or names (at most 400 characters; for
  tuples, generics and library types too), so read it before asking again.
  Extension methods and given instances for the type come with it, after the members, as `ext (s: String) def toTitle: String  // owner`
  and `given Show[Span]  // owner` (`// StringOps via Predef.augmentString` for a conversion or implicit class): the implicit scope
  (companions of the type, its parents and type arguments, package objects) and what the session imported (Predef,
  CollectionConverters, and the `import` lines you evaluated). One footer line, `… ext: describeExt("Vector")`, names the
  classpath-wide call: `describeExt("String", filter = "^to")` and `describeGivens("Span")` list every scope (about 3 s the
  first time, milliseconds after) and mark lines that exist only behind a missing import with `[import os.Path.*]`. A
  "not a member" error also names near extension methods, and the import when one exists. A tuple receiver names the element
  that has the member (`(String, Span) has no until; _2: Span does → x._2.until`) and `+` on a non-String says to use `s"…$x…"`.
  Project classes are not on the REPL classpath unless `SCALA_REPL_EXTRA_CLASSPATH=<classes dirs, ':'-separated>` was
  set when the session started; without it only indexed types that the REPL can already load get the member hint.
- `srcs(Seq(path…), maxLinesPerFile)` — several files at once, numbered and capped, when the targets are
  already known.
- `show(pathEnd)` or `os.read` — whole file, last resort.

Bind the wide result and print only the fields the next step reads. For a semantic question prefer
`usagesOf`/`semanticIndex` over text search; text answers "where the string is", not "what calls it".

If a generation or required name is invalid, the bridge rejects the request before evaluating the submitted Scala. Read `status` to discover current bindings. Rehydrate lost state with `init` only after you confirm the generation changed. A failed evaluation may have already performed side effects. Check what happened before retrying.

To start fresh when a separate context is needed, choose a distinct name:

```sh
./scala_repl_add new-session experiment
SCALA_REPL_SESSION=experiment ./scala_repl_add status
```

Use the same `SCALA_REPL_SESSION` value for that session's later calls. The original session remains available. The generation guard checks the names declared in the request. Scala code still needs to read those values for reuse to occur.

The guarded launcher replaces bare evaluations and `eval` / `run`. If an older bridge is still running, start a distinct named session to preserve it, or stop it when its state is no longer needed.

Run the session smoke test with `scala-cli run .agents/skills/scala-repl/tests/SessionSmoke.scala -- ./scala_repl_add`.

Saved knowledge: `saveHelper(name, purpose)` keeps a compiled top-level definition that the bridge reloads at every REPL start (`helpers()`, `dropHelper(name)`; a helper that no longer compiles is skipped and listed), and `note(text, "path:line")` / `notes(filter, prune)` keep facts that show STALE once a cited file changes; both live in `<root>/.repl-session/`, shared by every session of the root, and `scala_repl_add help` lists them (tests: `scala-cli run .agents/skills/scala-repl/tests/KnowledgeTests.scala`).

## Process calls and recovery

Use `os.RelPath(relative)` when joining a tracked path that contains slashes. Use a plain string for a single path segment.

```scala
val relative = ".agents/skills/scala-repl/SKILL.md"
val path = os.pwd / os.RelPath(relative)
require(os.exists(path), s"Missing file: $path")
val result = os.proc("rtk", "git", "status", "--short", "--", relative)
  .call(cwd = os.pwd, timeout = 10000L, stderr = os.Pipe, check = false)
println(s"exit=${result.exitCode}")
println(result.out.text())
println(result.err.text())
require(result.exitCode == 0)
```

- `os.proc(...).call(timeout = ...)` takes milliseconds as a `Long`. The separate `shT` helper takes seconds. Keep synchronous process calls comfortably below the REPL evaluation deadline. For a longer build, use the bridge's background build facility and check its result separately.
- If the bridge fails to start, run `scala_repl_add status` for diagnostics. A Scala CLI cache permission denial requires the runtime's normal filesystem approval. After an evaluation timeout or reconnect, check whether the bridge kept its state and recreate only missing bindings.
- After an interrupted mutation or a failed assertion, check the current state in a separate read-only call before retrying. For a Git commit, inspect the commit's actual file list and the remaining index/worktree status. A hook can change the tree even when the commit command names explicit paths.
- When diagnosing missing Git diagnostics, capture both output streams and the exit code. If a proxy suppresses the details, run the specific check through `rtk proxy git`.

## Searching Scala code: use `semanticIndex`, not text scanning

When the task is to find where something is defined or used in Scala code
(usages, callers, config keys' consumers, call sites), query `semanticIndex`
first. Do not `os.walk` + regex over `.scala` files unless the repo has no
SemanticDB (check with `scala_repl_add help` / compile first).

```scala
println(usagesOf("OAuthTokenService|getOAuthToken", 40).mkString("\n"))   // file:line ROLE name
println(findSymbols("CatHeadersFlow").map(i => (i.symbol, i.kind)))
```

The index loads on first use and stays loaded for the current JVM generation. Paths are
relative to the repo's SemanticDB root. Text scanning is for non-Scala files
(yml, conf, json, md).

Run `scala_repl_add help` to list what is preloaded (`os`, `SemanticIndex`,
`semanticProjectRoot`, lazy `semanticIndex`, `findSymbols`, `usagesOf`, common imports) before writing code.

Defaults are Scala `3.8.4` and core `0.9.1`. `os-lib` is preloaded in both the
bridge REPL. For another project, set
`SCALA_REPL_SCALA_VERSION` and `SCALA_REPL_CORE_VERSION` before `start`. Set
`SCALA_REPL_ROOT` to use a root other than the current directory.

The bridge keeps REPL state across calls. Compile errors and exceptions do not
affect it. If the REPL dies (e.g. `System.exit`) or an eval exceeds the timeout
(60 s, `SCALA_REPL_EVAL_TIMEOUT_SECONDS` at `start`), the bridge restarts it and
returns a new generation with an empty manifest. Check status before rehydrating state.

Each named session runs a REPL from its project root. Evaluations execute Scala with
the current user's permissions over a private `.repl-session` socket; use only
in a trusted workspace and do not expose the socket.

Write REPL code as multi-line quoted heredocs (`-- <<'SCALA'` … `SCALA`), with nothing after the closing line. In Claude Code,
Scala braces next to quotes trip the shell checks ("Contains brace with quote character") even when `scala_repl_add` is
allowed; `hooks/approve-repl-heredoc.sh` is a PreToolUse(Bash) hook that approves exactly this heredoc shape and nothing
else (install line in its header; tests: `bash tests/approve-hook-tests.sh`). Calling a Map or Seq value with `()`
(`semanticIndex.symbols()`) gets a one-line hint to drop the parentheses. Run `scala_repl_add help` for the preloaded helpers plus the live scala-semantic MCP
tool catalog and `SemanticIndex` API, generated at run time (cached; refreshed
when `scalasemantic-mcp` or `mcp-tools.sc` changes).

Compose dependent steps in one program and publish intermediate results needed by later requests. `corpus: Vector[Doc]` (every text/config file, read once) and
`searchText(regex, limit, pathPrefix, exts)` replace grep/rg; filter and group them in Scala
instead of piping. `help` lists the preloaded functions (generated from `repl-init.scala`)
and examples.

`scala_repl_add index [<repo-dir>] [--force]` compiles an sbt repo with SemanticDB
(`set ThisBuild / semanticdbEnabled := true`, `Test/compile`; no build files are
changed). Without arguments it lists repo roots and their index status. Use it
instead of text scanning when a repo has no `.semanticdb` files, then restart
the bridge.

Text search hits in indexed Scala files carry `[in Owner.name]` (the nearest
definition); pass that name to `usagesOf` to continue semantically. `show`, `ctx`
and `enclosing` are preloaded (see `help`). `worktrees/` is excluded by default.

Compile before querying SemanticDB; restart after recompiling to reload the lazy
index, and stop the bridge when done.

For one-off sessions, use the REPL command above; piped stdin may be unreliable
with JLine.

## Long editing sessions (Claude Code)

Cost of a long edit is mostly the context, not tool output: Haiku bills every request over 100K prompt tokens at the long-context
rate, ~2/3 of a tasks-1-3 run. Measured setup (graph-explorer plan Tasks 1-3, Haiku, 3 runs, `typed-footprint-results.md` round 12):
$0.26/run vs $0.55 (one session) and $0.73 (old skill), hidden tests equal or better.

- One fresh session per plan task; at the end of each, write a handoff of at most 15 lines (done, changed files, open issues,
  saved helpers) and start the next task from it. The REPL session stays running across them.
- Compact before 100K: `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE` as a percentage of the reported context window (9 for a 1M window ≈ 88K).
- Put tool rules (REPL call form, query index, verification through `compile`/`test`) in `--append-system-prompt` or CLAUDE.md,
  never only in the task prompt: compaction summarises the prompt and drops them.
- Verify with `compile`/`test`, not raw `mill`: compact verdicts, half the verification runs.
- Expect re-reads after each compaction (more requests, about double the wall time); prefer `brief`/`bodyOf` slices over whole files.
