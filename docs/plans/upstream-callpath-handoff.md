# Upstream proposal: data hand-off edges for callPath

Status: proposal only. The ScalaSemantic source (/Users/viktorskalinins/IdeaProjects/my/ScalaSemanticMCP, tag v0.9.1-3) was read, not edited.

## Finding

`Analyzer.callPath` (analysis/.../Analyzer.scala, def callPath, ~line 1545) walks `callGraph` (~line 1851): caller -> callee edges between
**methods only** (`index.isMethod` on both ends), each reference attributed to the most recent method definition in source order. On the
benchmark target (graph-explorer 8de661c) `callPath(WsHost.make, Marks.add)` returns an empty path. `valueFlow` starts from a val, binding or
parameter and follows its references; the chain here has no such binding (a case class is built as an argument and matched elsewhere), so it
ends at an `external_boundary` terminal. Neither finds WsHost.scala:90, Interpreter.scala:95, CanvasOps.scala:88.

## Edge to add: data hand-off

Definition A builds a case class / enum case value (`UiEvent.RangeMarked(...)`); definition B matches it (pattern) or reads its members; no call
connects A and B. Add edge A -> B labelled `via = UiEvent.RangeMarked`, located at A's construction site.

## How it is computed from SemanticDB (as in call_me_maybe .agents/skills/scala-repl/queries.scala, callPath section)

1. Enclosing definition per occurrence (class, object, def, val), needed because `callGraph` only knows methods.
2. Builds: synthetics whose symbol is `<Case>.apply` (tree extent kept), plus references to `<Case>#`<init>``.
3. Reads, per case class T: strong = a companion reference (`T.`) outside any construction extent (a pattern) or a member access `T#x`;
   weak = a bare type reference `T#` (signature, ascription).
4. Edge A -> B for every B that reads what A builds, B != A. Tiers, widest last: edges via a type read in <= 4 definitions, <= 12, then
   weak reads. A type read in many definitions (Span, Id) says nothing about where a value goes.
5. Ties among equal-length chains: fewest hand-offs, then the one whose read is nearest the next hop's call line (heuristic).
Also needed for the target chain: synthetics (implicit/apply) as reference edges, and override dispatch (a call to an abstract member continues at its overriders).

## Tests

- Fixture (call_me_maybe tests/fixtures/queries/modA/src/Flow.scala): `Emitter.emit` builds `Msg.Save`, `Reducer.reduce` matches it:
  expect one hop with via = Msg.Save at Flow.scala:27; then reduce -> Vault.store continues as a call.
- Gap fixture (`Gap.start` -> `Tail.run`): empty path, partial chains and the missing edge named.
- Benchmark-shaped check: a three-hop chain (build in one def, rebuild as another case class in a second, match in a third) returns all three
  call sites in order.
- Negative: a widely read type (read in > 12 definitions) creates no edge.
- Property: adding hand-off edges never lengthens a path that exists without them (narrow tiers first).
