//> using scala 3.8.4
//> using dep io.circe::circe-parser:0.14.14
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep io.github.mercurievv::scalasemantic-core:0.9.1
//> using dep io.github.mercurievv::scalasemantic-analysis:0.9.1
//> using dep ch.epfl.scala::tasty-query:1.8.0
//> using file ../markdown-navigation.scala
//> using file ../describe.scala
//> using file ../library-types.scala
//> using file ../extensions.scala
//> using file ../queries.scala
//> using file ../mdbuild.scala

// Tests for the Markdown navigation rows and the typed build/test reports (mdbuild.scala) on fixtures:
//
//   scala-cli run .agents/skills/scala-repl/tests/MdBuildTests.scala            (from the project root)
//   MDBUILD_DUMP=1 scala-cli run .../MdBuildTests.scala                         (also prints every output)
//
// tests/fixtures/md: small Markdown files (fences, setext headings, nested sections, an append-only log, links);
// tests/fixtures/mill: Mill output captured from a real graph-explorer run (ok, one munit failure, compile errors) plus a scalatest sample.
// Exit code 1 when any check fails.

final case class MbCheck(name: String, failure: Option[String])
def mbcheck(name: String)(ok: Boolean, detail: => String = ""): MbCheck = MbCheck(name, if ok then None else Some(detail))

@main def mdBuildTests(): Unit =
  val here = os.Path(sys.props.getOrElse("user.dir", "."))
  val fx = Iterator(here / ".agents" / "skills" / "scala-repl" / "tests" / "fixtures", here / "fixtures", here / "tests" / "fixtures").find(os.exists).getOrElse(here / "fixtures")
  val mdRoot = fx / "md"
  def doc(p: String): (String, Vector[String]) = (p, os.read.lines(mdRoot / os.RelPath(p)).toVector)
  val docs = Vector("log.md", "guide.md", "sub/rules.md").map(doc)
  def lines(p: String) = doc(p)._2
  val dump = sys.env.contains("MDBUILD_DUMP")
  def show(label: String, r: Any): Unit = if dump then println(s"--- $label\n$r")
  def txt(r: Any): Vector[String] = r.toString.linesIterator.toVector
  def jrows(s: String): Vector[io.circe.Json] = io.circe.parser.parse(s.linesIterator.next()).toOption.flatMap(_.asArray).getOrElse(Vector.empty)
  def mill(n: String) = os.read(fx / "mill" / n)
  val resolve = (src: String, t: String) => MarkdownNavigation.resolveLocalLink(mdRoot.toString, src, t)

  // markdown
  val outline = MdNav.outline("log.md", lines("log.md"), 3, 40)
  val outline2 = MdNav.outline("log.md", lines("log.md"), 2, 40)
  val outlineCap = MdNav.outline("log.md", lines("log.md"), 3, 2)
  val setext = MdNav.outline("guide.md", lines("guide.md"), 3, 40)
  val sec = MdNav.section("log.md", lines("log.md"), "ADR-0002 — Two renderer tiers", 40, false)
  val secNested = MdNav.section("log.md", lines("log.md"), "ADR-0002", 40, true)
  val secRx = MdNav.section("log.md", lines("log.md"), "tiers", 40, false)
  val secShow = MdNav.section("log.md", lines("log.md"), "ADR-0001", 1, false)
  val secAmb = MdNav.section("log.md", lines("log.md"), "ADR-000", 40, false)
  val secNone = MdNav.section("log.md", lines("log.md"), "nothing here", 40, false)
  val secLast = MdNav.section("log.md", lines("log.md"), "Last entry", 40, false)
  val secSetext = MdNav.section("guide.md", lines("guide.md"), "Setup", 40, false)
  val recent = MdNav.recent("log.md", lines("log.md"), 2, 1, 0)
  val recentH3 = MdNav.recent("log.md", lines("log.md"), 5, 1, 3)
  val found = MdNav.find(docs, "decision", 30, true, n => s"mdFind(\"decision\", show = $n)")
  val foundCap = MdNav.find(docs, "decision", 1, true, n => s"mdFind(\"decision\", show = $n)")
  val foundBad = MdNav.find(docs, "(", 30, true, _ => "")
  val foundFence = MdNav.find(docs, "not a heading", 30, false, _ => "")
  val back = MdNav.linksTo(docs, "log.md", resolve, 30, n => s"mdLinksTo(\"log.md\", show = $n)")
  val backRules = MdNav.linksTo(docs, "sub/rules.md", resolve, 30, _ => "")
  val backNone = MdNav.linksTo(docs, "nothing.md", resolve, 30, _ => "")

  // build and test reports
  val okTest = Mb.testReport("ui.common", 0, mill("ok.txt"), 23, 15, "", ".repl-session/build-last.log", _ => None, n => s"test(\"ui.common\", show = $n)")
  val failTest = Mb.testReport("ui.common", 1, mill("test-fail.txt"), 6, 15, "", ".repl-session/build-last.log", _ => None, n => s"test(\"ui.common\", show = $n)")
  val scalaTest = Mb.testReport("demo", 1, mill("scalatest-fail.txt"), 3, 15, "", "", _ => None, _ => "")
  val cOk = Mb.compileReport("ui.common", 0, mill("ok.txt"), 5, 15, "", "", _ => "")
  val cFail = Mb.compileReport("ui.common", 1, mill("compile-fail.txt"), 3, 15, "", ".repl-session/build-last.log", n => s"compile(\"ui.common\", show = $n)")
  val cFailCap = Mb.compileReport("ui.common", 1, mill("compile-fail.txt"), 3, 2, "", "", n => s"compile(\"ui.common\", show = $n)")
  val cNoParse = Mb.compileReport("x", 2, "mill x.compile\nboom: no such module\n", 1, 15, "", "log", _ => "")
  val tOnTestCompileFail = Mb.testReport("ui.common", 1, mill("compile-fail.txt"), 3, 15, "", "log", _ => None, _ => "")
  val tNoTests = Mb.testReport("m", 0, "mill m.test\n", 1, 15, "", "log", _ => None, _ => "")
  val scalac2 = Mb.compileErrors(Mb.lines("100] [error] app/src/A.scala:12:5: not found: value foo\n100] [error] one error found\n"))
  val scala3dash = Mb.compileErrors(Mb.lines("100] [error] -- [E007] Type Mismatch Error: app/src/B.scala:4:9 ----\n100] [error] 4 |  val x: Int = \"a\"\n100] [error]   |               ^^^\n100] [error]   |               Found:    (\"a\" : String)\n100] [error]   |               Required: Int\n"))
  val dupErrs = Mb.compileErrors(Mb.lines(mill("compile-fail.txt") + "\n" + mill("compile-fail.txt")))
  val runSuites = Mb.suiteRuns(Mb.lines(mill("ok.txt")))
  val testSrc = Vector(
    ("ui/common/test/src/graphx/ui/common/MarksSuite.scala", Vector("class MarksSuite extends FunSuite:", "  test(\"a\") { 1 }", "  test(\"b with \\\"q\\\"\") { 2 }")),
    ("ui/common/test/src/graphx/ui/common/LawsSuite.scala", Vector("class LawsSuite extends DisciplineSuite:", "  checkAll(\"laws\", rules)")),
    ("ui/common/src/graphx/ui/common/Marks.scala", Vector("class NotASuite extends Suite:", "  test(\"main\") { 1 }")),
    ("ui/other/test/src/Other.scala", Vector("class OtherSuite extends FunSuite:", "  test(\"o\") { 1 }")))
  val tests = Mb.testsOf(testSrc, "ui.common", false, 30)
  val testsNames = Mb.testsOf(testSrc, "ui/common/test", true, 30)

  // process boundary: the one-job-at-a-time, never-block contract with fake commands
  val runner = BuildRunner(os.pwd, Vector("sh", "-c"), 30)
  val quick = runner.run("quick", Vector("printf 'a\\nb\\n'"), 5)
  val slowFirst = runner.run("slow", Vector("sleep 3; echo done"), 1)
  val busy = runner.run("other", Vector("echo x"), 1)
  val slowFinal = runner.run("slow", Vector("sleep 3; echo done"), 10)
  val failing = runner.run("bad", Vector("echo oops; exit 3"), 5)
  val cancelled = { runner.run("hang", Vector("sleep 30"), 1); runner.cancel() }

  Vector("outline" -> outline, "outline lvl2" -> outline2, "outline cap" -> outlineCap, "setext outline" -> setext, "section" -> sec, "section nested" -> secNested,
    "section rx" -> secRx, "section show 2" -> secShow, "section ambiguous" -> secAmb, "section none" -> secNone, "section last" -> secLast, "section setext" -> secSetext,
    "recent" -> recent, "recent H3" -> recentH3, "find" -> found, "find cap" -> foundCap, "find bad" -> foundBad, "find fence" -> foundFence, "links to log" -> back,
    "links to rules" -> backRules, "links none" -> backNone, "test ok" -> okTest, "test fail" -> failTest, "test scalatest" -> scalaTest, "compile ok" -> cOk,
    "compile fail" -> cFail, "compile cap" -> cFailCap, "compile no parse" -> cNoParse, "test on compile fail" -> tOnTestCompileFail, "test no tests" -> tNoTests,
    "tests of" -> tests, "tests of names" -> testsNames).foreach((l, r) => show(l, r))

  val checks = Vector(
    // outline
    mbcheck("outline: header with size, one line per heading with level and line range")(
      txt(outline).head == "log.md  28 lines, 418 chars, 6 sections" && txt(outline).head.endsWith("6 sections"), txt(outline).head),
    mbcheck("outline: headings inside a fence are not listed, nesting is indented")(
      outline.map(_.s.title) == Vector("Decision log", "ADR-0001 — Build a custom tool", "ADR-0002 — Two renderer tiers", "Consequences", "ADR-0003 — Positions are ephemeral", "ADR-0004 — Last entry") &&
        txt(outline).exists(_.startsWith("  ## ADR-0002")) && txt(outline).exists(_.startsWith("    ### Consequences")), outline.toString),
    mbcheck("outline: line ranges end before the next heading of the same level")(
      outline.items.find(_.s.title.startsWith("ADR-0002")).exists(h => h.s.from == 10 && h.s.to == 20) && outline.items.find(_.s.title.startsWith("ADR-0004")).exists(_.s.to == 28), outline.toString),
    mbcheck("outline: maxLevel hides deeper headings and says so")(!outline2.map(_.s.title).contains("Consequences") && txt(outline2).head.contains("to level 2"), outline2.toString),
    mbcheck("outline: capped output names the exact next call")(txt(outlineCap).last == "+4 more: mdOutline(\"log.md\", maxLevel = 3, show = 6)", outlineCap.toString),
    mbcheck("outline: setext headings")(setext.map(_.s.title) == Vector("Guide", "Setup", "Usage") && setext.items.head.s.level == 1 && setext.items(1).s.level == 2, setext.toString),
    // section
    mbcheck("section: body lines to the first nested heading, nested titles in the note, path:line header")(
      txt(sec).head.startsWith("log.md:10-20  ## ADR-0002 — Two renderer tiers  (11 lines") && sec.map(_.text) == Vector("Decision: WebGL overview, DOM detail.") && txt(sec).last.startsWith("nested: ### Consequences (L14-20"), sec.toString),
    mbcheck("section: nested = true includes the nested bodies and the fenced text")(
      secNested.map(_.text).contains("Needs virtualisation.") && secNested.map(_.text).contains("## not a heading") && !txt(secNested).last.startsWith("nested:"), secNested.toString),
    mbcheck("section: a regex finds the heading when the title is not exact")(txt(secRx).head.contains("ADR-0002"), secRx.toString),
    mbcheck("section: show caps body lines and the footer repeats the call")(secShow.size == 2 && txt(secShow).exists(_.startsWith("+1 more: mdSection(\"log.md\", \"ADR-0001 — Build a custom tool\", show = ")), secShow.toString),
    mbcheck("section: several matches list candidates with path:line")(secAmb.isEmpty && txt(secAmb).head.contains("4 headings match") && txt(secAmb).exists(_.contains("log.md:5")), secAmb.toString),
    mbcheck("section: no match lists headings")(secNone.isEmpty && txt(secNone).head.contains("no heading matches") && txt(secNone).head.contains("ADR-0001"), secNone.toString),
    mbcheck("section: last section runs to the end of file")(secLast.map(_.text).contains("Decision: keep it.") && txt(secLast).head.startsWith("log.md:26-28"), secLast.toString),
    mbcheck("section: setext heading skips its underline")(secSetext.map(_.text).exists(_.startsWith("Run the build")) && !secSetext.map(_.text).contains("-----"), secSetext.toString),
    mbcheck("section: json rows carry at = path:line")(jrows(sec.json).forall(r => r.hcursor.get[String]("at").exists(_.matches("log.md:\\d+"))) && jrows(sec.json).size == 1, sec.json),
    // recent
    mbcheck("recent: last n entries of the commonest level, file order, first line each")(
      recent.map(_.title) == Vector("ADR-0003 — Positions are ephemeral", "ADR-0004 — Last entry") && recent.items.last.first == Vector("Decision: keep it.") && txt(recent).head == "log.md: last 2 of 4 '##' sections (file order, the last is the newest)", recent.toString),
    mbcheck("recent: explicit level")(recentH3.size == 1 && recentH3.items.head.title == "Consequences", recentH3.toString),
    mbcheck("recent: json")(jrows(recent.json).size == 2 && jrows(recent.json).head.hcursor.get[String]("at") == Right("log.md:22"), recent.json),
    // find
    mbcheck("find: path:line in \"Section\" with a snippet, case-insensitive")(
      found.exists(h => h.path == "log.md" && h.line == 8 && h.section == "ADR-0001 — Build a custom tool") &&
        txt(found).exists(_.startsWith("log.md:8 in \"ADR-0001 — Build a custom tool\"  Decision: build.")), found.toString),
    mbcheck("find: text in a fence belongs to the enclosing section, no snippet when off")(foundFence.size == 1 && txt(foundFence).exists(_.endsWith("in \"Consequences\"")), foundFence.toString),
    mbcheck("find: capped with the exact next call, bad regex reported")(txt(foundCap).exists(_.startsWith("+")) && txt(foundCap).exists(_.contains("mdFind(\"decision\", show = ")) && txt(foundBad).last.startsWith("bad regex"), foundCap.toString + foundBad),
    // links
    mbcheck("linksTo: inline links resolved relative to the source, external and other targets skipped")(
      back.map(h => (h.path, h.line)).toSet == Set(("guide.md", 9), ("sub/rules.md", 3)) && back.size == 3 && backRules.map(h => (h.path, h.line)) == Vector(("log.md", 24)), back.toString + backRules),
    mbcheck("linksTo: section of each link, none prints (none)")(back.items.find(_.path == "guide.md").exists(_.section == "Setup") && txt(backNone).last == "(none)", back.toString),
    // test report
    mbcheck("test: totals from every 'Test run ... finished' line")(
      txt(okTest).head == "ui.common: 164 passed, 0 failed, 0 ignored (164 total, 20 suites, 23s)" && okTest.size == 1 && runSuites.size == 20 && runSuites.map(_.total).sum == 164, okTest.toString),
    mbcheck("test: a failure gives path:line, suite.test and the first message line")(
      txt(failTest).head == "ui.common: 163 passed, 1 failed, 0 ignored (164 total, 20 suites, 6s)" && failTest.size == 2 &&
        txt(failTest)(1) == "ui/common/test/src/graphx/ui/common/MarksSuite.scala:10  MarksSuite.adding to nothing gives the range: values are not the same", failTest.toString),
    mbcheck("test: no ANSI codes, no full log")(!failTest.toString.contains(27.toChar.toString) && failTest.toString.length < 400 && mill("test-fail.txt").length > 7000, failTest.toString),
    mbcheck("test: json has the counts row first and the failure rows")(
      jrows(failTest.json).size == 2 && jrows(failTest.json).head.hcursor.downField("counts").get[Int]("failed") == Right(1) && jrows(failTest.json).head.hcursor.get[String]("status") == Right("failed") &&
        jrows(failTest.json)(1).hcursor.get[String]("at") == Right("ui/common/test/src/graphx/ui/common/MarksSuite.scala:10"), failTest.json),
    mbcheck("test: scalatest FAILED block, ignored counted")(
      txt(scalaTest).head == "demo: 5 passed, 1 failed, 1 ignored (7 total, 2 suites, 3s)" && txt(scalaTest).exists(_ == "CalcSpec.scala:21  CalcSpec.divides: 4 did not equal 5"), scalaTest.toString),
    mbcheck("test: a compile failure of the test module is reported as errors, not as no tests")(
      txt(tOnTestCompileFail).head.contains("did not run, compile FAILED, 3 errors") && tOnTestCompileFail.size == 4, tOnTestCompileFail.toString),
    mbcheck("test: no test lines and exit 0 is no-tests, not a pass")(txt(tNoTests).head.startsWith("m: no test results parsed (exit 0") && jrows(tNoTests.json).head.hcursor.get[String]("status") == Right("no-tests"), tNoTests.toString),
    // compile report
    mbcheck("compile: ok with warning count")(txt(cOk).head == "ui.common compile: ok (1 warnings, 5s)", cOk.toString),
    mbcheck("compile: errors as path:line: message, three from Mill's block format")(
      txt(cFail).head == "ui.common compile: FAILED, 3 errors (0 warnings, 3s)" && txt(cFail).drop(1) == Vector(
        "ui/common/src/graphx/ui/common/Marks.scala:20: Found:    (\"x\" : String) Required: Int",
        "ui/common/src/graphx/ui/common/Marks.scala:21: Found:    (3 : Int) Required: String",
        "ui/common/src/graphx/ui/common/Marks.scala:22: Not found: missingName"), cFail.toString),
    mbcheck("compile: deduplicated, capped with the exact next call")(dupErrs.size == 3 && txt(cFailCap).last == "+1 more: compile(\"ui.common\", show = 4)" && cFailCap.size == 4, cFailCap.toString),
    mbcheck("compile: scalac one-liners and Scala 3 dash headers")(
      scalac2 == Vector(Mb.CompileError("app/src/A.scala", 12, "not found: value foo")) && scala3dash.map(_.toString) == Vector("app/src/B.scala:4: Found:    (\"a\" : String) Required: Int"), scalac2.toString + scala3dash),
    mbcheck("compile: failure without parsable errors shows the last lines and the log path")(txt(cNoParse).head.contains("no error location parsed") && txt(cNoParse).head.contains("full log log") && txt(cNoParse).last.contains("boom"), cNoParse.toString),
    // testsOf
    mbcheck("testsOf: suites of the module's test dirs only, literal test names")(
      tests.map(r => (r.name, r.tests.size)) == Vector(("LawsSuite", 0), ("MarksSuite", 2)) && tests.items.find(_.name == "LawsSuite").exists(_.generated) && tests.items.find(_.name == "MarksSuite").exists(_.tests.contains("b with \\\"q\\\"")), tests.toString),
    mbcheck("testsOf: module spelled with a slash or .test, names listed on request")(testsNames.size == 2 && txt(testsNames).exists(_ == "    - a") && txt(tests).head.contains("2 suites, 2 literal"), testsNames.toString),
    // runner
    mbcheck("runner: a quick job returns its output")(quick.exists(o => o.exit == 0 && o.text == "a\nb\n"), quick.toString),
    mbcheck("runner: a slow job returns control after waitSec, a different job waits its turn, the same call collects it")(
      slowFirst.left.exists(_.contains("still running")) && busy.left.exists(_.startsWith("busy: slow")) && slowFinal.exists(_.text.trim == "done"), s"$slowFirst / $busy / $slowFinal"),
    mbcheck("runner: exit codes pass through, cancel kills what runs")(failing.exists(o => o.exit == 3 && o.text.trim == "oops") && cancelled == "cancelled 1 build(s)", s"$failing / $cancelled")
  )
  val failed = checks.filter(_.failure.isDefined)
  checks.foreach(c => println(s"${if c.failure.isEmpty then "ok  " else "FAIL"} ${c.name}${c.failure.fold("")(f => s"\n     $f")}"))
  println(s"${checks.size - failed.size}/${checks.size} passed")
  if failed.nonEmpty then sys.exit(1)