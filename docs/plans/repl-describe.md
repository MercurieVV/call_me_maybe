# Plan: type descriptions from the REPL (`describe`)

Status: phases 0-3 and 3b (extension methods, givens, tuple and `+` hints) implemented 2026-12-03; phase 4 measured 2026-12-03 (`docs/benchmark/repl-describe-results.md`: no measurable effect at n=4). Phase 0 census: `docs/benchmark/repl-error-census.md`. Skill: `.agents/skills/scala-repl`.

## User story

The worker LLM holds a value or a type name in the REPL and doesn't know what it can call on it.
It asks the REPL, gets the callable members as compact signatures, and picks the next call. When
it guesses a member that doesn't exist, the compile error already carries the closest real
members, so no extra round trip is needed.

## Principles

- **Minimal text.** One member per line, signature only, no prose or headers beyond one footer.
  Example:
  ```
  Marks#  (12 declared, 3 inherited)
  def add(m: Mark): Marks
  def remove(id: MarkId): Marks
  val all: Vector[Mark]
  … +9  describe("Marks", page = 2)
  ```
- **Pagination.** Default page = 20 members. Footer: remaining count plus the exact call for the
  next page. No footer when everything fits.
- **Source = scalasemantic-core.** Project types come from SemanticDB: `semanticIndex.info(sym)`
  gives `ClassSignature.declarations` and `parents`, and each member's `MethodSignature` /
  `ValueSignature`. Rendering uses scalameta's `Print.signature(Format.Compact, sig, symtab)`
  (already in `semanticdb-shared`, a core dependency), with a `PrinterSymtab` backed by
  `semanticIndex.info`.
- **Known gap: library types.** SemanticDB covers project sources only, so members inherited from
  library parents (stdlib, os-lib) are missing. These are listed as `inherits: <Parent>
  (library, not indexed)` instead of being guessed. Library types are described by phase 3 (`library-types.scala`).

## API (in `repl-init.scala`)

```scala
describe(name: String, filter: String = "", page: Int = 1, inherited: Boolean = true): String
describe[T](x: T)(using ct: ClassTag[T]): String   // erased class -> SemanticDB symbol
describeSym(symbol: String, …): String              // exact SemanticDB symbol, e.g. "graphx/ui/common/Marks."
```

- `name`: display name or a qualified suffix. If ambiguous, return candidate symbols (one per
  line, paginated), not a guess.
- `filter`: regex on member name, or `":Ret"` for return-type match (e.g. `":Option"`).
- Order: declared first (source order), then inherited by parent; skip synthetic members,
  `Any`/`Object` members, and case-class boilerplate (`copy$default$N`, `_1`…). Show
  `given` and `extension` members marked as such.

## Auto-hint on compile error (bridge)

In `repl-bridge.scala`, after an evaluation fails:

1. Match `value (\w+) is not a member of ([\w.\[\]]+)` and `Not found: (\w+)`.
2. For "not a member": run `describe(T, filter = <near names>)` in the same session, filtered to
   the 5 members nearest to the wrong name by edit distance. Append them under one line
   `members of T near "x":`.
3. For "Not found": suggest the 5 nearest bound REPL names and indexed symbols.
4. Cap the appended text at about 400 chars, and add nothing when there's no match. The error text
   itself stays unchanged.

## Phases and tasks

**Phase 0: baseline (no model spend).**
- Script `scripts/repl-error-census.scala` over stored transcripts: Claude runs under
  `…/scratchpad/bench/*/transcripts` and dsh `~/agent-eval-long/runs/*/transcript.jsonl`.
- Count REPL evaluations, how many fail with "not a member" / "Not found", and the turns spent
  until the next successful evaluation.
- Output: `docs/benchmark/repl-error-census.md`. This sets the target; skip phase 2 if failures
  are under 5% of evaluations.

**Phase 1: `describe` on project types.**
1. `PrinterSymtab` over `semanticIndex`, and a member walk (declared + project parents,
   linearized, de-duplicated by name and signature).
2. `describe` / `describeSym` / `describe[T]`, filter, pagination, compact render.
3. Tests in `.agents/skills/scala-repl/tests` against a fixture project: a case class, an object,
   a trait with a project parent, overloads, a given, an extension, and a 30-member type for
   pagination.
4. Document in `SKILL.md`, `repl-api.txt` and `investigator.md`: one line each, with an example.

**Phase 2: auto-hint in the bridge.**
1. Error matcher plus follow-up `describe` call. Keep it pure: error text in, hint text out,
   unit-tested on captured error strings.
2. Wire it into the evaluate path, with the cap and a no-match no-op.
3. Tests: one fixture each for a wrong member, a wrong name, and an unrelated error (no hint).

**Phase 3: library types. Done 2026-12-03** (the census showed every member miss was on a library receiver).
- `.agents/skills/scala-repl/library-types.scala` (`LibraryTypes`), wired into `TypeDescription.byName`, `byClass` and `near`.
  Same output contract as project types (one member per line, 20 per page, exact next-page footer, name or `:Ret` filter,
  declared, then static/companion (`Name.x` prefix), then inherited with `// Parent`); declared members are sorted
  (constructors, vals, defs, types, then name) because TASTy does not keep source order.
- Source: `tasty-query` 1.8.0 over the REPL classpath plus `java.base` (1.9+ is built with Scala 3.10, TASTy 28.10, which
  the 3.8 compiler cannot read; 1.8.0 reads the 3.8 stdlib). It also reads Scala 2 pickles (scalameta SemanticDB classes
  come out with real parameter names) and Java classfiles (parameter names are absent, so Java members print types
  only: `def charAt(Int): Char`). Java reflection is the fallback for classes the TASTy classpath lacks (JDK modules
  other than java.base, REPL-defined classes, anything it fails on); header is tagged `[reflection]`, Scala-compiled
  classes print zero-argument members without parentheses, generics come from the Signature attribute.
- Lazy: the classpath index is built on the first library lookup (about 1 s in the REPL), never at startup.
- Names: `describe("os.Path")`, `describe("(String, Int)")`, `describe("Vector[Int]")` (arguments substitute the class
  type parameters), short names tried in the order scala, collection.immutable, collection, util, java.lang, os, concurrent,
  semanticdb, meta, java.nio.file, java.util, java.io, java.time. Project names win.
- Values: `describe(x)` uses the static view of the runtime class: skip anonymous, synthetic, hidden (lambda), scope-private
  (Vector1, Map3), non-public and JDK-internal (sun.*, jdk.internal.*) classes, superclass before interfaces; module classes
  are the object itself. `List(1)` ends at `::`, which carries all of List's members as inherited.
- Hint: the bridge parses tuple, generic and qualified receivers; nearest names use distance max(2, len/3) and fall back to
  the type's own members (a tuple's `_1`, `_2`); two evidence-driven rules: `+` names `toString`, `Unit` explains that the
  call returned nothing. Offline hit rate on the recorded failures: `docs/benchmark/repl-hint-hitrate.md` (script
  `scripts/repl-hint-hitrate.scala`).
- Limits: Scala 3 match types and `Tuple` operations are shown raw or skipped (a tuple does not inherit from `Tuple`/`*:`);
  inherited members are seen from the described class, so method type parameters keep their own names; extension methods
  from implicit scopes (cats syntax, `Predef`) and anything in packages (`os` itself) are not listed; reflection loses
  variance, bounds on classes, implicit/using markers and (without `-parameters`) names.

**Phase 3b: extension methods and givens, tuple and `+` hints. Done 2026-12-03.**
- `extensions.scala` (`Extensions`), wired into `describe`, the compile-error hint, `describeExt` and `describeGivens` (repl-init), the
  bridge (file list; `import` lines of successful evaluations are reported to `Extensions.setSessionImports`).
- Output: `ext (s: String) def toTitle: String  // graphx.util.Text`; `given Show[Span]  // owner`; conversions and implicit classes
  `ext (x: String) def capitalize: String  // StringOps via Predef.augmentString`; typeclass syntax
  `ext (a: Span) def show: String  // Show via given Show[Span]`. Classpath-only lines end with `[import X.*]` or `[import X.given]`.
- Scopes: (a) implicit scope: companions of the type, its parents and type arguments, package objects, and the givens among
  them whose typeclass declares extensions; (b) imported: `Extensions.currentImports` (Predef, CollectionConverters, circe auto
  from repl-init, plus the session's own imports as the bridge saw them; selectors `.*`, `.given`, `.name`, `.{a, b}`);
  (c) classpath-wide: every module with extensions or givens, built once. (a)+(b) are in `describe` (header gets `, N ext`; one
  footer line `… ext: describeExt("T")` on the last page); (c) is `describeExt` / `describeGivens`.
- Sources: TASTy (tasty-query: `isExtensionMethod`, `isGivenOrUsing`, implicit defs, Scala 2 pickles) first; for project objects
  that TASTy lacks, SemanticDB. SemanticDB has no extension flag: a method is an extension when its definition line has
  `extension (...)` before `def`, or the nearest less indented line above starts with `extension` (sources read from
  `Extensions.sourceRoot`, which repl-init sets). Givens and implicits come from the GIVEN and IMPLICIT properties.
- Precision: receivers match by class (type arguments and bounds are not checked, opaque types by their own name); a bare type
  variable receiver counts only when the member needs a typeclass instance (`using Show[A]`) that exists for the type; a
  conversion's target contributes the members it declares (not what it inherits), minus names the type has itself;
  deprecated conversions and conversions from `Any` are skipped; typeclass syntax is read from the class that declares it, not
  its parents. Match-type receivers, inline givens and macro-derived instances are not seen.
- Cost (graph-explorer, 29 classpath dirs, real bridge session): default describe 4-8 ms warm; the first describe of a session pays
  the TASTy classpath build (about 2.5 s here, 0.8 s on a small classpath); `describeExt` first call 3.4 s (scan 3.2 s, 653 modules),
  3-12 ms after. Hints never trigger the scan: they read the classpath index only once built, and always the SemanticDB index.
- Hints: a tuple receiver names the element that has the member (`(String, Span) has no until; _2: Span does → x._2.until`; near
  names across elements when none has it exactly; the tuple's own fields otherwise). `+` on a value that is not a String or number
  gets one line (`X has no +: use s"...$x..." or x.toString + "..."`) without a REPL call. Offline hit rate after both:
  strict 3/25 (unchanged), loose 13/25 (was 11/25); see `docs/benchmark/repl-hint-hitrate.md`.
- TASTy reading no longer fails as a whole when one classpath entry is unreadable (a project root on the classpath made every
  library lookup fall back to reflection); readable entries are kept.

**Phase 4: measure.**
- Rerun the census on new worker runs: `bench-run.scala` T2 recon at Haiku, about $0.04 each.
  Compare the failed-evaluation rate, worker requests and cost against the phase 0 baseline.
  Optionally rerun the same probe on the dsh tiered arm.

## Acceptance

- `describe("Marks")` on graph-explorer returns the same member set as MCP `members` (declared)
  in ≤ 25 lines.
- Pagination is exact: the pages concatenate to the full member list.
- A wrong-member compile error includes the right member in the hint, for all fixtures.
- Phase 4: fewer failed worker evaluations per question than the baseline, with no rise in worker
  cost.

## Open questions

- Should `describe[T]` keep type arguments? `ClassTag` erases them; a `Type[T]` macro needs
  separate compilation in the REPL. Start erased.
- Should auto-hints also fire for `type mismatch`, showing the expected type's constructors? Decide
  after phase 0.