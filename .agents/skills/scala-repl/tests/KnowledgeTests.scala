//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep io.circe::circe-parser:0.14.14
//> using file ../knowledge.scala
//> using file ../notes.scala

// Tests for saved helpers (Knowledge), notes (Notes) and the bridge/REPL plumbing around them.
//
//   scala-cli run .agents/skills/scala-repl/tests/KnowledgeTests.scala
//
// Part 1 is pure: definition parsing, the helper file format, save/drop, notes with sha staleness and prune.
// Part 2 starts a real bridge on a fixture project in a temp dir (a few minutes cold): save a helper, restart the bridge,
// call it; a broken helper is skipped and reported; notes go stale after an edit and prune removes them.
// Set KNOWLEDGE_TESTS_SKIP_BRIDGE=1 to run part 1 only. Exit code 1 when any check fails.

import java.nio.file.Path
import scala.util.control.NonFatal

final case class Check(name: String, failure: Option[String])

def check(name: String)(ok: Boolean, detail: => String = ""): Check =
  Check(name, if ok then None else Some(detail))

@main def knowledgeTests(): Unit =
  val here = os.Path(sys.props.getOrElse("user.dir", "."))
  val skill = Iterator(here / ".agents" / "skills" / "scala-repl", here, here / os.up).find(d => os.exists(d / "scala_repl_add")).getOrElse(here)
  val K = Knowledge
  val project = os.temp.dir(prefix = "knowledge-fixture-")
  val proot: Path = project.toNIO
  os.write(project / "src" / "Foo.scala", "package fx\nobject Foo:\n  def one = 1\n", createFolders = true)
  os.write(project / "docs" / "a.md", "# A\ntext\n", createFolders = true)
  val state = (project / ".repl-session").toNIO
  os.makeDir.all(project / ".repl-session")

  // definitions
  val code = """import scala.util.Try
    |import os.*
    |
    |/** doc */
    |def refsByModule(rx: String): Map[String, Int] =
    |  val x = 1
    |
    |  Map("a" -> x)
    |val (p, q) = (1, 2)
    |lazy val table = Vector(1, 2)
    |case class Pt(x: Int)
    |object Pt:
    |  val zero = Pt(0)
    |given ord: Ordering[Pt] = Ordering.by(_.x)
    |given Ordering[String] = Ordering.String
    |var counter = 0
    |extension (s: String) def shout = s.toUpperCase
    |println("go")
    |def multi(
    |  a: Int
    |): Int = a
    |""".stripMargin
  val defs = K.definitions(code)
  val defNames = defs.map(_._1)
  val sigs = Vector("def f(x: Int = 3): Int = x", "def g[A](xs: List[A])(k: Int => Int): A =", "object O:", "case class Pt(x: Int)", "val z: Int = 4").map(s => K.signature(s))

  val helpersA = Vector(K.Helper("a", "def a: Int", "first", "def a: Int = 1"), K.Helper("b", "def b(x: Int): Int", "multi\tline", "import os.*\ndef b(x: Int): Int =\n  x + 1\n\nval k = 2"))
  val rendered = K.render(helpersA)
  val parsed = K.parse(rendered)
  val recorded = state.resolve("t.defs.scala")
  K.writeHelpers(recorded, Vector(K.Helper("twice", "", "", "def twice(x: Int): Int = x * 2")))
  val saveMissing = K.save(state, recorded, "nope", "p")
  val saveNoPurpose = K.save(state, recorded, "twice", "  ")
  val saved1 = K.save(state, recorded, "twice", "doubles\nan int")
  val saved2 = K.save(state, recorded, "twice", "doubles an int (v2)")
  val helperFile = K.readHelpers(state.resolve("helpers.scala"))
  val listed = K.list(state, state.resolve("none.tsv"))
  val listedSkipped = { K.writeAtomic(state.resolve("r.tsv"), K.renderReport(K.LoadReport(Vector.empty, Vector("twice" -> "Not found: x")))); K.list(state, state.resolve("r.tsv")) }
  val dropMissing = K.drop(state, "ghost")
  val dropped = K.drop(state, "twice")
  val afterDrop = K.list(state, state.resolve("none.tsv"))
  val report = K.LoadReport(Vector("a", "b"), Vector("c" -> "Not found: zz\ttab"))
  val reportBack = K.parseReport(K.renderReport(report))
  val errorText = "-- [E006] Not Found Error: /x.scala:3:4 ---\n1 |  foo\n  |  ^^^\n  |Not found: foo\n1 error found"

  val alignedError = "-- [E006] Not Found Error: .repl-session/eval-1.scala:1:17 ---\n1 |def broken: Int = nope + 1\n  |                  ^^^^\n  |                  Not found: foo\n1 error found"

  // notes
  val N = Notes
  val nf = state.resolve("notes.jsonl")
  val n0 = N.list(proot, nf, "", false)
  val noRef = N.add(proot, nf, "plain fact, no file", Seq.empty)
  val added = N.add(proot, nf, "Foo.one is the answer", Seq("src/Foo.scala:3", "docs/a.md"))
  val addedAbs = N.add(proot, nf, "absolute ref works", Seq((project / "docs" / "a.md").toString + ":1-2"))
  val badRef = N.add(proot, nf, "x", Seq("src/Missing.scala:1"))
  val outside = N.add(proot, nf, "x", Seq("../escape.txt:1"))
  val sameAgain = N.add(proot, nf, "Foo.one is the answer", Seq("src/Foo.scala:3", "docs/a.md"))
  val fresh = N.list(proot, nf, "", false)
  os.write.append(project / ".repl-session" / "notes.jsonl", "not json at all\n")
  os.write.over(project / "src" / "Foo.scala", "package fx\nobject Foo:\n  def one = 2\n")
  val stale = N.list(proot, nf, "", false)
  val filtered = N.list(proot, nf, "absolute", false)
  val pruned = N.list(proot, nf, "", true)
  val afterPrune = N.list(proot, nf, "", false)
  val keptRaw = os.read(project / ".repl-session" / "notes.jsonl")
  os.remove(project / "docs" / "a.md")
  val missing = N.list(proot, nf, "", false)

  val pure = Vector(
    check("definitions: named top-level defs, vals, objects, classes and named givens, in order; patterns, vars, extensions, anonymous givens and statements skipped")(
      defNames == Vector("refsByModule", "table", "Pt", "ord", "multi"), defNames.toString),
    check("definitions: the evaluation's imports lead each source, comments stay with their def, a blank line inside a body stays")(
      defs.head._2.startsWith("import scala.util.Try\nimport os.*\n/** doc */\ndef refsByModule") && defs.head._2.contains("  val x = 1\n\n  Map(\"a\" -> x)") && !defs.head._2.contains("val (p, q)"), defs.head._2),
    check("definitions: a case class and its companion join under one name; a multi-line parameter list is one chunk")(
      defs.find(_._1 == "Pt").exists(d => d._2.contains("case class Pt(x: Int)") && d._2.contains("object Pt:\n  val zero = Pt(0)")) && defs.last._2.endsWith("): Int = a"), defs.toString),
    check("signature: cut at the top-level equals sign, defaults and function types do not cut it")(
      sigs == Vector("def f(x: Int = 3): Int", "def g[A](xs: List[A])(k: Int => Int): A", "object O", "case class Pt(x: Int)", "val z: Int"), sigs.toString),
    check("format: render then parse is the identity, purpose and signature stay on one line")(
      parsed == helpersA.map(h => h.copy(purpose = h.purpose.replace('\t', ' '))), parsed.toString),
    check("save: an unknown name and an empty purpose are refused with a message")(saveMissing.startsWith("not saved: no evaluation") && saveNoPurpose.startsWith("not saved: give a purpose"), saveMissing + saveNoPurpose),
    check("save: copies the recorded source, flattens the purpose, and a second save replaces in place")(
      saved1 == "saved helper twice: def twice(x: Int): Int" && saved2.startsWith("saved helper twice") && helperFile.size == 1 &&
        helperFile.head.purpose == "doubles an int (v2)" && helperFile.head.source == "def twice(x: Int): Int = x * 2", helperFile.toString),
    check("list: signature and purpose per line, a skipped helper is marked with its error")(
      listed == "def twice(x: Int): Int  // doubles an int (v2)" && listedSkipped.endsWith("[SKIPPED at start: Not found: x]"), listed + "|" + listedSkipped),
    check("drop: removes the entry, reports an unknown name")(dropMissing == "no saved helper 'ghost'" && dropped.startsWith("dropped helper twice") && afterDrop == "no saved helpers", dropped + afterDrop),
    check("report: tab-separated file round-trips")(reportBack == report.copy(skipped = Vector("c" -> "Not found: zz tab")), reportBack.toString),
    check("errorLine: the compiler's message line (also when aligned under the caret), not the code line")(
      K.errorLine(errorText) == "Not found: foo" && K.errorLine(alignedError) == "Not found: foo", K.errorLine(errorText) + "|" + K.errorLine(alignedError)),
    // notes
    check("notes: empty file")(n0 == "no notes", n0),
    check("notes: add confirms with an id; an unknown file or a path outside the root writes nothing")(
      added.startsWith("noted [") && added.endsWith("(2 refs)") && noRef.endsWith("(0 refs)") && badRef.startsWith("not noted: ref is not a file") && outside.startsWith("not noted: ref outside"), List(added, badRef, outside).toString),
    check("notes: the same note again replaces itself; absolute paths under the root are stored relative")(
      sameAgain == added && addedAbs.startsWith("noted") && fresh.linesIterator.size == 4 && fresh.contains("docs/a.md:1-2") && !fresh.contains(project.toString), fresh),
    check("notes: fresh notes are all valid")(fresh.startsWith("notes: 3 valid, 0 stale"), fresh),
    check("notes: editing a cited file marks its notes STALE, valid ones first, with the file named; an unparsable line is kept and counted")(
      stale.linesIterator.next() == "notes: 2 valid, 1 stale, 1 unreadable line(s) kept" && stale.linesIterator.toVector.drop(1).head.contains("plain fact") &&
        stale.contains("(src/Foo.scala changed)") && stale.linesIterator.toVector.last.startsWith("STALE ["), stale),
    check("notes: the filter narrows by text or ref and still marks staleness")(filtered.contains("absolute ref works") && !filtered.contains("plain fact") && !filtered.contains("Foo.one"), filtered),
    check("notes: prune removes every stale note, keeps valid ones and unparsable lines, and says how many")(
      pruned.startsWith("notes: 2 valid, pruned 1 stale") && !pruned.contains("STALE") && afterPrune.startsWith("notes: 2 valid, 0 stale") && keptRaw.contains("not json at all") && !keptRaw.contains("Foo.one"), pruned + "\n" + keptRaw),
    check("notes: a deleted cited file is stale as missing")(missing.contains("(docs/a.md missing)"), missing)
  )

  // part 2: a real bridge
  val bridgeChecks =
    if sys.env.contains("KNOWLEDGE_TESTS_SKIP_BRIDGE") then Vector.empty[Check]
    else
      val root = os.temp.dir(prefix = "knowledge-bridge-")
      os.write(root / "doc.md", "# Doc\nfact lives here\n")
      val session = "kt" + java.lang.Long.toString(System.nanoTime, 36).takeRight(8)
      def add(args: String*) =
        os.proc(Seq((skill / "scala_repl_add").toString) ++ args)
          .call(cwd = root, env = Map("SCALA_REPL_ROOT" -> root.toString, "SCALA_REPL_SESSION" -> session), stderr = os.Pipe, timeout = 600000L, check = false)
      def say(args: String*): String =
        val r = add(args*)
        r.out.text().trim + (if r.exitCode == 0 then "" else "\n[exit " + r.exitCode + "] " + r.err.text())
      def start(): String = say("start")
      // stop answers before the process has removed its socket; wait for it, or the next start reaches a closing server
      def stop(): Unit =
        say("stop")
        Iterator.range(0, 60).takeWhile(_ => { Thread.sleep(500); add("status").exitCode == 0 }).foreach(_ => ())
      val checks = scala.collection.mutable.ArrayBuffer.empty[Check]
      try
        val s0 = start()
        val saveOut = say("init", "--publish", "seed:Int", "--", "def twice(x: Int): Int = x * 2\nval seed = 1\nprintln(saveHelper(\"twice\", \"doubles an int\"))")
        val unsaved = say("continue", "--require", "seed", "--", "def bad(x: Int): Int = missingName\nprintln(saveHelper(\"bad\", \"never compiled\"))")
        val unsaved2 = say("continue", "--require", "seed", "--", "println(saveHelper(\"bad\", \"never compiled\"))")
        val hf1 = os.read(root / ".repl-session" / "helpers.scala")
        stop()
        val s1 = start()
        val called = say("init", "--publish", "s:Int", "--", "val s = twice(21)\nprintln(s)")
        val listing = say("continue", "--require", "s", "--", "println(helpers())")
        val helpOut = say("help")
        val preloadedOut = say("help", "preloaded")
        // a helper that no longer compiles sits between two good ones
        val broken = K.render(K.readHelpers((root / ".repl-session" / "helpers.scala").toNIO) ++ Vector(
          K.Helper("broken", "def broken: Int", "stale helper", "def broken: Int = notDefinedAnywhere + 1"),
          K.Helper("thrice", "def thrice(x: Int): Int", "triples an int", "def thrice(x: Int): Int = x * 3")))
        stop()
        os.write.over(root / ".repl-session" / "helpers.scala", broken)
        val s2 = start()
        val afterBroken = say("init", "--publish", "t:Int", "--", "val t = thrice(twice(7))\nprintln(t)\nprintln(helpers())")
        // notes through the REPL
        val noted = say("continue", "--require", "t", "--", "println(note(\"fact is in doc.md\", \"doc.md:2\"))\nprintln(notes())")
        os.write.over(root / "doc.md", "# Doc\nchanged\n")
        val staleOut = say("continue", "--require", "t", "--", "println(notes())")
        val prunedOut = say("continue", "--require", "t", "--", "println(notes(prune = true))\nprintln(notes())")
        // the REPL restarted after a crash loads the helpers again
        val crash = say("continue", "--require", "t", "--", "System.exit(0)")
        val afterCrash = say("init", "--publish", "u:Int", "--", "val u = twice(5)\nprintln(u)")
        checks += check("bridge: start with no helpers reports an empty list")(s0.contains("\"helpers\":{\"loaded\":[],\"skipped\":[]}"), s0)
        checks += check("bridge: saveHelper in the evaluation that defined it saves what compiled")(saveOut.contains("saved helper twice: def twice(x: Int): Int") && hf1.contains("//@helper\ttwice\tdef twice(x: Int): Int\tdoubles an int\n"), saveOut + "\n" + hf1)
        checks += check("bridge: a definition from a failed evaluation is not recorded")(unsaved.contains("Not found") && unsaved2.contains("not saved: no evaluation") && !hf1.contains("bad"), unsaved + "\n" + unsaved2)
        checks += check("bridge: after a bridge restart the saved helper is loaded, reported, and callable")(s1.contains("\"loaded\":[\"twice\"]") && called == "42", s1 + "\n" + called)
        checks += check("helpers(): lists the saved helper with its purpose")(listing.contains("def twice(x: Int): Int  // doubles an int"), listing)
        checks += check("help: names the saved helpers and the new REPL functions")(helpOut.contains("Saved helpers for this root") && helpOut.contains("def twice(x: Int): Int  // doubles an int") && preloadedOut.contains("saveHelper(name: String, purpose: String)") && preloadedOut.contains("callersOf(name: String"), helpOut.take(1500) + preloadedOut.take(1500))
        checks += check("bridge: a broken helper is skipped and reported, the others load, startup succeeds")(
          s2.contains("\"loaded\":[\"twice\",\"thrice\"]") && s2.contains("\"name\":\"broken\"") && s2.contains("notDefinedAnywhere"), s2)
        checks += check("bridge: the loaded helpers work, helpers() marks the skipped one")(
          afterBroken.linesIterator.next() == "42" && afterBroken.contains("[SKIPPED at start:") && afterBroken.contains("notDefinedAnywhere"), afterBroken)
        checks += check("notes through the REPL: add, valid, stale after an edit, pruned")(
          noted.contains("noted [") && noted.contains("notes: 1 valid, 0 stale") && staleOut.contains("STALE [") && staleOut.contains("(doc.md changed)") &&
            prunedOut.contains("pruned 1 stale") && prunedOut.contains("no notes"), noted + "\n" + staleOut + "\n" + prunedOut)
        checks += check("bridge: after the REPL is restarted on a crash the helpers are loaded again")(crash.contains("previous definitions are lost") && afterCrash == "10", crash + "\n" + afterCrash)
      catch case NonFatal(e) => checks += check("bridge: tests ran to the end")(false, e.toString)
      finally
        stop()
        os.remove.all(root)
      checks.toVector

  val checks = pure ++ bridgeChecks
  val failed = checks.filter(_.failure.isDefined)
  checks.foreach(c => println(s"${if c.failure.isEmpty then "PASS" else "FAIL"} ${c.name}"))
  failed.foreach(c => println(s"--- ${c.name}\n${c.failure.getOrElse("")}"))
  println(s"${checks.size - failed.size}/${checks.size} passed")
  os.remove.all(project)
  if failed.nonEmpty then sys.exit(1)