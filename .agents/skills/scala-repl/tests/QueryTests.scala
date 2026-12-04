//> using scala 3.8.4
//> using dep io.github.mercurievv::scalasemantic-core:0.9.1
//> using dep io.github.mercurievv::scalasemantic-analysis:0.9.1
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep ch.epfl.scala::tasty-query:1.8.0
//> using dep io.circe::circe-parser:0.14.14
//> using file ../describe.scala
//> using file ../library-types.scala
//> using file ../extensions.scala
//> using file ../queries.scala

// Tests for the answer-shaped queries (queries.scala: Nav, Qr) against a compiled fixture with main and test modules.
//
//   scala-cli run .agents/skills/scala-repl/tests/QueryTests.scala            (from the project root)
//   QUERY_DUMP=1 scala-cli run .../QueryTests.scala                          (also prints every query output)
//
// Compiles tests/fixtures/queries/ with SemanticDB into a temp dir, indexes it, and checks outputs against facts read off the fixture.
// Exit code 1 when any check fails.

import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

final case class QCheck(name: String, failure: Option[String])

def qcheck(name: String)(ok: Boolean, detail: => String = ""): QCheck =
  QCheck(name, if ok then None else Some(detail))

@main def queryTests(): Unit =
  val here = os.Path(sys.props.getOrElse("user.dir", "."))
  val fixtureDir = Iterator(here / ".agents" / "skills" / "scala-repl" / "tests" / "fixtures" / "queries", here / "fixtures" / "queries", here / "tests" / "fixtures" / "queries")
    .find(os.exists).getOrElse(here / "fixtures" / "queries")
  val out = os.temp.dir(prefix = "queries-fixture-")
  val files = os.walk(fixtureDir).filter(_.ext == "scala").sortBy(_.toString)
  val compile = os.proc(Seq("scala-cli", "compile", "--server=false") ++ files.map(_.toString) ++ Seq(
    "-O", "-Xsemanticdb", "-O", s"-semanticdb-target:${out}", "-O", s"-sourceroot:${fixtureDir}"))
    .call(cwd = fixtureDir, check = false, stderr = os.Pipe)
  if compile.exitCode != 0 then
    println(s"fixture did not compile:\n${compile.out.text()}")
    sys.exit(2)
  val ix = SemanticIndex.fromProject(out.toString)
  val nav = Nav(ix, identity, p => scala.util.Try(os.read.lines(fixtureDir / os.RelPath(p)).toVector).toOption)
  val dump = sys.env.contains("QUERY_DUMP")
  def show(label: String, r: Any): Unit = if dump then println(s"--- ${label}\n${r}")
  def txt(r: Any): Vector[String] = r.toString.linesIterator.toVector

  val callers = nav.callersOf("Marks.add")
  val callers2 = nav.callersOf("Marks.add", depth = 2)
  val callersMain = nav.callersOf("Marks.add").main
  val callersTest = nav.callersOf("Marks.add", scope = "test")
  val ambiguous = nav.callersOf("add")
  val missing = nav.callersOf("Nope")
  val typoed = nav.callersOf("Marx")
  val fullSym = nav.callersOf("q/Marks.add().")
  val members = nav.members("Marks")
  val memberFilter = nav.members("Marks", filter = ":Marks")
  val overloads = nav.members("Marks.add")
  val cases = nav.enumCases("Conflict")
  val sealedCases = nav.enumCases("Shape")
  val fieldsCircle = nav.fields("Circle")
  val fieldsDup = nav.fields("Conflict.Dup")
  val refs = nav.refCounts("Marks")
  val refsType = nav.refCounts("q/Marks#")
  val tests = nav.testsReferencing("Marks", "Circle", "Host")
  val testsOne = nav.testsReferencing("Circle")
  val path = nav.callPath("Other.run", "Marks.add")
  val pathNone = nav.callPath("Marks.size", "Other.run")
  val pathDispatch = nav.callPath("Other.viaPlugin", "FancyPlugin.run")
  val pathFromObject = nav.callPath("Other", "Marks.add")
  val pathOverride = nav.callPath("Pipeline.boot", "Vault.store")
  val pathValue = nav.callPath("Pipeline.mapAll", "Vault.store")
  val pathGiven = nav.callPath("Ctx.useGiven", "Vault.store")
  val pathData = nav.callPath("Emitter.emit", "Reducer.reduce")
  val pathDataFar = nav.callPath("Emitter.emit", "Vault.store")
  val pathGap = nav.callPath("Gap.start", "Vault.store")
  val subs = nav.subtypes("Plugin")
  val subsDirect = nav.subtypes("Plugin", transitive = false)
  val supers = nav.supertypes("FancyPlugin")
  val where = nav.whereIs("add")
  val big = nav.callersOf("Marks.add", show = 2)
  val byModule = nav.callersOf("Marks.add", depth = 2).byModule

  Vector(
    "callers" -> callers, "callers d2" -> callers2, "callers main" -> callersMain, "callers test" -> callersTest, "ambiguous" -> ambiguous,
    "missing" -> missing, "typo" -> typoed, "full symbol" -> fullSym, "members" -> members, "members :Marks" -> memberFilter, "overloads" -> overloads,
    "enum" -> cases, "sealed" -> sealedCases, "fields Circle" -> fieldsCircle, "fields Dup" -> fieldsDup, "refCounts" -> refs, "refCounts type" -> refsType,
    "tests 3" -> tests, "tests 1" -> testsOne, "callPath" -> path, "callPath none" -> pathNone, "callPath dispatch" -> pathDispatch, "callPath from object" -> pathFromObject, "callPath override" -> pathOverride, "callPath value" -> pathValue, "callPath given" -> pathGiven, "callPath data" -> pathData, "callPath data far" -> pathDataFar, "callPath gap" -> pathGap,
    "subtypes" -> subs, "subtypes direct" -> subsDirect, "supertypes" -> supers, "whereIs add" -> where, "capped" -> big, "byModule" -> byModule
  ).foreach((l, r) => show(l, r))

  def callerLines(q: Qr[Caller]): Set[String] = q.items.map(c => s"${c.at} ${c.encl}").toSet
  def jsonRows[A](q: Qr[A])(using A <:< Row): Vector[io.circe.Json] =
    io.circe.parser.parse(q.json.linesIterator.next()).toOption.flatMap(_.asArray).getOrElse(Vector.empty)
  val checks = Vector(
    // callers: every call site of the overloads, with the enclosing definition from SemanticDB ranges
    qcheck("callers: 5 sites with enclosing definitions")(
      callerLines(callers) == Set("modA/src/Model.scala:26 Marks.add", "modA/src/Host.scala:11 Host.step", "modA/src/Host.scala:15 Host.seeded", "modA/src/Host.scala:26 Host.multi", "modB/test/src/MarksSuite.scala:6 MarksSuite.check"), callerLines(callers).toString),
    qcheck("callers: .main / .test split")(callersMain.size == 4 && callersMain.forall(!_.isTest) && callersTest.size == 1 && callersTest.head.at.path == "modB/test/src/MarksSuite.scala" && callersTest.size == callers.test.size, s"${callersMain} / ${callersTest}"),
    qcheck("callers: depth 2 adds the callers of the enclosing definitions")(
      callers2.size == 8 && callers2.filter(_.depth == 2).map(c => s"${c.at} ${c.encl}").toSet == Set("modA/src/Host.scala:7 Host.handle", "modA/src/Host.scala:18 Host.both", "modA/src/Host.scala:19 Host.both"), callers2.toString),
    qcheck("callers: a one-line item and no source text")(txt(callers).forall(l => !l.contains("def ") && !l.contains("val ")) && txt(callers)(1) == "modA/src/Host.scala:11 in Host.step", txt(callers).mkString("|")),
    qcheck("callers: imports are not callers")(!callerLines(nav.callersOf("Marks")).exists(_.startsWith("modB/src/Other.scala:3")), callerLines(nav.callersOf("Marks")).toString),
    qcheck("callers: byModule counts")(byModule.items.map(_.toString).toSet == Set("modA main=7 test=0", "modB main=0 test=1"), byModule.toString),
    // names
    qcheck("name: ambiguous short name gives one candidate line")(txt(ambiguous).size == 1 && ambiguous.isEmpty && txt(ambiguous).head.contains("q.Marks.add (def)") && txt(ambiguous).head.contains("q.Other.add (def)"), ambiguous.toString),
    qcheck("name: missing gives the nearest names")(missing.isEmpty && txt(missing).head.contains("no symbol matches") && txt(typoed).head.contains("Marks"), s"${missing} / ${typoed}"),
    qcheck("name: a full SemanticDB symbol resolves to that symbol only")(fullSym.size >= 1 && fullSym.size < callers.size, fullSym.toString),
    qcheck("name: bad scope is named")(txt(nav.callersOf("Marks", scope = "x")).head.contains("scope must be"), ""),
    // members, cases, fields
    qcheck("members: declared signatures, one per line")(txt(members).contains("def add(m: Int): Marks") && txt(members).contains("def Marks.empty: Marks") && !members.exists(_.text.contains("toString")), members.toString),
    qcheck("members: return type filter")(memberFilter.forall(_.text.endsWith(": Marks")) && memberFilter.size >= 3, memberFilter.toString),
    qcheck("members: the overloads of one method")(overloads.size == 2, overloads.toString),
    qcheck("enumCases: names and parameters")(cases.map(_.toString).toSet == Set("Ping", "Dup(id: Int, name: String)", "Gone(reason: String)") && cases.size == 3, cases.toString),
    qcheck("enumCases: sealed trait falls back to direct subtypes")(sealedCases.map(_.name).toSet == Set("Circle", "Sq"), sealedCases.toString),
    qcheck("fields: case class parameters and where it is defined")(fieldsCircle.map(_.toString) == Vector("r: Double", "label: String") && fieldsCircle.title.contains("modA/src/Model.scala:9") && fieldsCircle.title.contains("case class"), fieldsCircle.toString),
    qcheck("fields: an enum case")(fieldsDup.map(_.toString) == Vector("id: Int", "name: String"), fieldsDup.toString),
    // reference counts
    qcheck("refCounts: split by module and main/test, type against term")(refs.nonEmpty && refs.exists(r => r.module == "modB" && r.isTest && r.typeRefs >= 1 && r.termRefs >= 1) && refs.exists(r => r.module == "modA" && !r.isTest), refs.toString),
    qcheck("refCounts: exact symbol counts the type only")(refsType.forall(_.termRefs == 0) && refsType.map(_.typeRefs).sum == refs.map(_.typeRefs).sum && refsType.map(_.typeRefs).sum < refs.map(_.total).sum, s"${refsType}\n${refs}"),
    qcheck("refCounts: import shown, main/test totals in the title")(refs.exists(_.imports == 1) && refs.title.contains("main") && refs.title.contains("test"), refs.toString),
    // tests
    qcheck("testsReferencing: test files only, per-name counts")(tests.map(_.path).toSet == Set("modB/test/src/MarksSuite.scala", "modA/test/src/HostSuite.scala") && tests.exists(h => h.path.endsWith("MarksSuite.scala") && h.counts.exists(_._1 == "Marks")), tests.toString),
    qcheck("testsReferencing: one name")(testsOne.map(_.path) == Vector("modB/test/src/MarksSuite.scala"), testsOne.toString),
    // call path
    qcheck("callPath: shortest chain with call sites and enclosing definitions")(
      path.map(s => s"${s.at} ${s.encl} -> ${s.calls}") == Vector("modB/src/Other.scala:6 Other.run -> Host.start", "modA/src/Host.scala:4 Host.start -> Host.handle", "modA/src/Host.scala:7 Host.handle -> Host.step", "modA/src/Host.scala:11 Host.step -> Marks.add"), path.toString),
    qcheck("callPath: a type as the start uses its members")(pathFromObject.nonEmpty && pathFromObject.head.encl.startsWith("Other"), pathFromObject.toString),
    qcheck("callPath: no static path says so")(pathNone.isEmpty && txt(pathNone).head.contains("no static call path"), pathNone.toString),
    qcheck("callPath: override dispatch is flagged")(pathDispatch.exists(_.dispatch) && pathDispatch.last.calls == "FancyPlugin.run", pathDispatch.toString),
    qcheck("callPath: a call to an abstract member continues at the implementation")(
      pathOverride.map(s => s"${s.encl} -> ${s.calls}") == Vector("Pipeline.boot -> Pipeline.drive", "Pipeline.drive -> Sink.put", "Sink.put -> FileSink.put", "FileSink.put -> Vault.store") && pathOverride.count(_.dispatch) == 1, pathOverride.toString),
    qcheck("callPath: a method passed as a value is a reference edge")(pathValue.size == 1 && !pathValue.head.dispatch && pathValue.head.at.line == 15 && pathValue.head.calls == "Vault.store", pathValue.toString),
    qcheck("callPath: an implicit argument from synthetics is an edge")(
      pathGiven.map(s => s"${s.encl} -> ${s.calls}") == Vector("Ctx.useGiven -> Ctx.limit", "Ctx.limit -> Vault.store") || pathGiven.map(_.calls).contains("Ctx.limit"), pathGiven.toString),
    qcheck("callPath: a case class built in one definition and matched in another is a data hand-off")(
      pathData.size == 1 && pathData.head.via == "Msg.Save" && pathData.head.at.path == "modA/src/Flow.scala" && pathData.head.at.line == 27 && pathData.head.encl == "Emitter.emit" && pathData.head.calls == "Reducer.reduce", pathData.toString),
    qcheck("callPath: a data hand-off continues into calls")(pathDataFar.map(_.calls) == Vector("Reducer.reduce", "Vault.store") && pathDataFar.head.via == "Msg.Save" && pathDataFar.last.via.isEmpty, pathDataFar.toString),
    qcheck("callPath: no path prints partial chains and the missing edge")(
      pathGap.isEmpty && txt(pathGap).head.contains("no static call path") && txt(pathGap).exists(_.contains("missing edge: Mid.one -> Tail.run")) && txt(pathGap).exists(_.contains("modA/src/Flow.scala:35 in Gap.start -> Mid.one")) && txt(pathGap).exists(_.contains("modA/src/Flow.scala:39 in Tail.run -> Vault.store")) && txt(pathGap).size <= 10, pathGap.toString),
    // hierarchy
    qcheck("subtypes: transitive and direct")(subs.map(_.name).toSet == Set("q.BasePlugin", "q.FancyPlugin") && subsDirect.map(_.name) == Vector("q.BasePlugin"), s"${subs} / ${subsDirect}"),
    qcheck("supertypes: nearest first")(supers.map(_.name).take(2) == Vector("q.BasePlugin", "q.Plugin"), supers.toString),
    qcheck("whereIs: candidates with locations")(where.map(_.name).toSet == Set("q.Marks.add", "q.Other.add") && where.forall(_.at.line > 0), where.toString),
    // output shape
    qcheck("footer: +N more names the exact next call")(txt(big).last == "+3 more: callersOf(\"Marks.add\", show = 5)" && txt(big).size == 4, big.toString),
    qcheck("footer: absent when everything is shown")(!txt(callers).exists(_.startsWith("+")), callers.toString),
    qcheck("empty result prints (none)")(txt(nav.callersOf("Host.unrelated")).last == "(none)", nav.callersOf("Host.unrelated").toString),
    // json: compact rows for the program that reads the result next
    qcheck("json: callers are one single-line array of row objects with at as path:line")(
      jsonRows(callers).size == 5 && !callers.json.contains("\n") && jsonRows(callers).forall(r => r.hcursor.get[String]("at").exists(_.matches(".+:\\d+")) && r.hcursor.get[String]("in").isRight && r.hcursor.get[Int]("depth") == Right(1)), callers.json),
    qcheck("json: .main filter and .all keep working")(jsonRows(callersMain).size == 4 && jsonRows(big.all).size == 5, callersMain.json),
    qcheck("json: a capped list shows its rows then the footer line")(
      big.json.linesIterator.toVector.size == 2 && jsonRows(big).size == 2 && big.json.linesIterator.toVector.last == "+3 more: callersOf(\"Marks.add\", show = 5)", big.json),
    qcheck("json: empty result is [] and an ambiguity note follows on its own line")(
      missing.json.linesIterator.toVector.head == "[]" && ambiguous.json.linesIterator.toVector.head == "[]" && ambiguous.json.linesIterator.size > 1, ambiguous.json),
    qcheck("json: fields, enumCases, refCounts, members, byModule, testsReferencing, subtypes, callPath")(
      jsonRows(fieldsCircle).forall(r => r.hcursor.get[String]("name").isRight && r.hcursor.get[String]("type").isRight) &&
        jsonRows(cases).forall(r => r.hcursor.get[String]("params").isRight && r.hcursor.get[String]("at").isRight) &&
        jsonRows(refs).exists(r => r.hcursor.get[String]("scope") == Right("test") && r.hcursor.get[Int]("type").isRight) &&
        jsonRows(members).forall(_.hcursor.get[String]("sig").isRight) &&
        jsonRows(byModule).map(_.hcursor.get[String]("module")).forall(_.isRight) &&
        jsonRows(tests).forall(r => r.hcursor.downField("counts").keys.exists(_.nonEmpty)) &&
        jsonRows(subs).map(_.hcursor.get[String]("name")).toSet == Set(Right("q.BasePlugin"), Right("q.FancyPlugin")) &&
        jsonRows(pathData).head.hcursor.get[String]("via") == Right("Msg.Save") && jsonRows(pathDispatch).exists(_.hcursor.get[Boolean]("dispatch") == Right(true)),
      fieldsCircle.json),
    qcheck("Qr behaves as a Seq")(callers.map(_.at.path).distinct.size == 3 && callers.toVector.size == 5 && callers.exists(_.isTest), "")
  )
  val failed = checks.filter(_.failure.isDefined)
  checks.foreach(c => println(s"${if c.failure.isEmpty then "ok  " else "FAIL"} ${c.name}${c.failure.fold("")(f => s"\n     $f")}"))
  println(s"${checks.size - failed.size}/${checks.size} passed")
  if failed.nonEmpty then sys.exit(1)