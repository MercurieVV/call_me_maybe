//> using scala 3.8.4
//> using dep io.github.mercurievv::scalasemantic-core:0.9.1
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep ch.epfl.scala::tasty-query:1.8.0
//> using file ../describe.scala
//> using file ../library-types.scala
//> using file ../extensions.scala
//> using file ../error-hints.scala

// Tests for TypeDescription (describe), LibraryTypes (TASTy / reflection) and ErrorHints (bridge auto-hint) against a compiled fixture.
//
//   scala-cli run .agents/skills/scala-repl/tests/DescribeTests.scala
//
// Compiles tests/fixtures/describe/Fixture.scala with SemanticDB into a temp dir, indexes it, and checks outputs.
// Exit code 1 when any check fails.

import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex

final case class Check(name: String, failure: Option[String])

def check(name: String)(ok: Boolean, detail: => String = ""): Check =
  Check(name, if ok then None else Some(detail))

def lines(s: String): Vector[String] = s.linesIterator.toVector

@main def describeTests(): Unit =
  val here = os.Path(sys.props.getOrElse("user.dir", "."))
  val fixtureDir = Iterator(here / ".agents" / "skills" / "scala-repl" / "tests" / "fixtures" / "describe", here / "fixtures" / "describe", here / "tests" / "fixtures" / "describe")
    .find(os.exists).getOrElse(here / "fixtures" / "describe")
  val out = os.temp.dir(prefix = "describe-fixture-")
  val fixtureFiles = Seq(fixtureDir / "Fixture.scala", fixtureDir / "ExtFixture.scala")
  // the fixture classes on the TASTy classpath (set before anything reads it), next to their SemanticDB
  val classpath = os.proc(Seq("scala-cli", "compile", "--server=false", "--print-class-path") ++ fixtureFiles.map(_.toString)).call(cwd = fixtureDir, check = false, stderr = os.Pipe).out.text().trim
  System.setProperty("scala.repl.extra.classpath", classpath.split(java.io.File.pathSeparator).filter(_.contains(".scala-build")).mkString(java.io.File.pathSeparator))
  val compile = os.proc(Seq("scala-cli", "compile", "--server=false") ++ fixtureFiles.map(_.toString) ++ Seq(
    "-O", "-Xsemanticdb", "-O", s"-semanticdb-target:$out", "-O", s"-sourceroot:$fixtureDir"))
    .call(cwd = fixtureDir, check = false, stderr = os.Pipe)
  if compile.exitCode != 0 then
    println(s"fixture did not compile:\n${compile.out.text()}")
    sys.exit(2)
  val ix = SemanticIndex.fromProject(out.toString)
  Extensions.sourceRoot.set(fixtureDir.toString)
  val D = TypeDescription

  val circle = D.byName(ix, "Circle")
  val marks = D.byName(ix, "Marks")
  val shape = D.byName(ix, "Shape")
  val big = D.byName(ix, "Big")
  val bigAll = D.entries(ix, Vector("fx/Big#"))
  val bigPages = Vector(1, 2).map(p => D.byName(ix, "Big", page = p))
  val bigBodies = bigPages.map(p => lines(p).drop(1).filterNot(_.startsWith("…")))

  val hintMember = "-- [E008] Not Found Error: ---\n1 |  fx.Marks.ad(Set(1), 2)\n  |  ^^^^^^^^^^^\n  |value ad is not a member of object fx.Marks"
  val hintName = "-- [E006] Not Found Error: ---\n1 |  usageOf(\"x\")\n  |  ^^^^^^\n  |Not found: usageOf - did you mean usagesOf?"

  // E171: `x.symbols()` where symbols is a Map or a Seq; error texts as recorded in the phase-4 runs
  val applyErr = "-- [E171] Type Error: ----------------------------------------------------------\n3 |val allSyms = semanticIndex.symbols().keys.toVector\n  |              ^^^^^^^^^^^^^^^^^^^^^^^\n  |missing argument for parameter key of method apply in trait MapOps: (key: String): scala.meta.internal.semanticdb.SymbolInformation\n1 error found"
  val applySeqErr = "-- [E171] Type Error: ----------------------------------------------------------\n2 |val wsOcc = semanticIndex.occurrences().filter(_._1.nonEmpty)\n  |            ^^^^^^^^^^^^^^^^^^^^^^^^^^^\n  |missing argument for parameter i of method apply in trait SeqOps: (i: Int): (String, Int)\n1 error found"
  val applyCalls = scala.collection.mutable.ArrayBuffer.empty[String]
  val applyHint = ErrorHints.hint(applyErr, Vector.empty, p => { applyCalls += p; None })
  val unrelated = "-- [E007] Type Mismatch Error: ---\n  |Found:    Int\n  |Required: String"
  val libMember = "value document is not a member of (String, scala.meta.internal.semanticdb.SymbolOccurrence)"
  val calls = scala.collection.mutable.ArrayBuffer.empty[String]
  // stands in for the REPL: runs the same lookups the generated program would print
  def fakeRun(program: String): Option[String] =
    calls += program
    val quoted = "\"([^\"]+)\"".r.findAllMatchIn(program).map(_.group(1)).toVector
    if program.contains("TypeDescription.near(") then Some(D.near(ix, quoted(0), quoted(1), 5, program.contains(", true)")))
    else Some(D.nearNames(ix, quoted(0), Vector("usagesOf", "findSymbols", "brief")))

  val baseChecks = Vector(
    // describe: case class + companion, project parent, library parent
    check("case class declared members")(
      Vector("val r: Double", "def area: Double", "def scaled(k: Double): Circle", "def diameter: Double", "def compare(that: Circle): Int", "new(val r: Double): Circle").forall(lines(circle).contains), circle),
    check("companion members are prefixed")(lines(circle).contains("def Circle.apply(r: Double): Circle"), circle),
    check("no case-class boilerplate")(!circle.contains("copy$default") && !circle.contains("_1") && !circle.contains("toString"), circle),
    check("inherited from a project parent, once")(lines(circle).count(_.startsWith("def label: String")) == 1 && lines(circle).count(_.contains("def scaled(")) == 1, circle),
    check("library parent named, not guessed")(lines(circle).head.contains("+lib: Ordered") && lines(circle).head.contains("Circle#"), circle),
    // object: overloads, given, type member
    check("overloads are separate lines")(lines(marks).count(_.startsWith("def add(")) == 2, marks),
    check("given is marked")(lines(marks).exists(_.startsWith("given given_Ordering_Circle: Ordering[Circle]")), marks),
    check("val and type members")(lines(marks).contains("val empty: Set[Int]") && lines(marks).contains("type Spans = Set[Int]"), marks),
    check("extension renders as a def with its receiver")(lines(marks).contains("def doubled(c: Circle): Circle"), marks),
    check("trait: abstract and concrete members")(lines(shape).contains("def area: Double") && lines(shape).contains("def label: String") && !shape.contains("new"), shape),
    // pagination
    check("page 1 has 20 members and the exact next call")(bigBodies(0).size == 20 && lines(big).last == "… +10  describe(\"Big\", page = 2)", big),
    check("page 2 has the rest and no next-page footer")(bigBodies(1).size == 10 && !bigPages(1).contains("… +"), bigPages(1)),
    check("pages concatenate to the full list")(bigBodies.flatten == bigAll && bigAll.size == 30 && bigAll.distinct.size == 30, bigBodies.flatten.toString),
    check("page past the end says so")(D.byName(ix, "Big", page = 5).contains("past the end"), D.byName(ix, "Big", page = 5)),
    // filters
    check("return-type filter")(D.entries(ix, Vector("fx/Big#"), ":Option").size == 10 && D.entries(ix, Vector("fx/Big#"), ":Option").forall(_.contains("Option[Int]")), D.entries(ix, Vector("fx/Big#"), ":Option").toString),
    check("name filter")(D.entries(ix, Vector("fx/Big#"), "m1\\d").size == 10, D.entries(ix, Vector("fx/Big#"), "m1\\d").toString),
    check("filtered footer keeps the filter")(D.byName(ix, "Big", filter = ":Int", inherited = false).contains("describe(\"Big\", filter = \":Int\", page = 2, inherited = false)"), D.byName(ix, "Big", filter = ":Int", inherited = false)),
    // resolution
    check("missing name")(D.byName(ix, "Nope").startsWith("no class, trait or object matching"), D.byName(ix, "Nope")),
    check("qualified name")(D.byName(ix, "fx.Shape") == shape, D.byName(ix, "fx.Shape")),
    check("describeSym matches describe")(D.bySymbols(ix, "fx/Shape#") == shape, D.bySymbols(ix, "fx/Shape#")),
    check("runtime class of a value")(D.byClass(ix, "fx.Circle") == D.bySymbols(ix, "fx/Circle#") && D.byClass(ix, "fx.Marks$") == marks, D.byClass(ix, "fx.Marks$")),
    // nearest names
    check("wrong member finds the right one")(D.near(ix, "fx.Marks", "ad").contains("def add(") && D.near(ix, "Marks", "remov").contains("def remove("), D.near(ix, "fx.Marks", "ad")),
    check("instance receiver ignores companion members")(!D.near(ix, "fx.Circle", "aply").contains("apply") && D.near(ix, "fx.Circle", "aply", 5, true).contains("def apply("), D.near(ix, "fx.Circle", "aply")),
    check("members beyond the threshold are not listed")(D.near(ix, "fx.Big", "m01x").linesIterator.size <= 6 && D.near(ix, "fx.Big", "m01x").contains("def m01("), D.near(ix, "fx.Big", "m01x")),
    check("wrong member on a class with an inherited parent")(D.near(ix, "fx.Circle", "diametr").contains("def diameter: Double") && D.near(ix, "fx.Circle", "lable").contains("def label: String"), D.near(ix, "fx.Circle", "lable")),
    check("unknown type gives nothing")(D.near(ix, "nope.Missing", "foo").isEmpty, D.near(ix, "nope.Missing", "foo")),
    check("wrong name finds bound and indexed names")(D.nearNames(ix, "usageOf", Vector("usagesOf", "brief")).contains("usagesOf") && D.nearNames(ix, "Circl", Vector.empty).contains("Circle"), D.nearNames(ix, "Circl", Vector.empty)),
    check("nothing close gives nothing")(D.nearNames(ix, "zzzzzzzz", Vector("brief")).isEmpty, D.nearNames(ix, "zzzzzzzz", Vector("brief"))),
    // matcher and hint
    check("matcher: wrong member")(ErrorHints.parse(hintMember) == Some(ErrorHints.Request.Member("fx.Marks", "ad", true)), ErrorHints.parse(hintMember).toString),
    check("matcher: instance receiver")(ErrorHints.parse("value untill is not a member of graphx.Span - did you mean sp.until?") == Some(ErrorHints.Request.Member("graphx.Span", "untill", false))),
    check("matcher: wrong name")(ErrorHints.parse(hintName) == Some(ErrorHints.Request.Name("usageOf")), ErrorHints.parse(hintName).toString),
    check("matcher: unrelated error")(ErrorHints.parse(unrelated).isEmpty, ErrorHints.parse(unrelated).toString),
    check("matcher: tuple receiver reaches the library lookup")(ErrorHints.parse(libMember) == Some(ErrorHints.Request.Member("(String, scala.meta.internal.semanticdb.SymbolOccurrence)", "document", false)), ErrorHints.parse(libMember).toString),
    check("hint for a wrong member names the right one")(ErrorHints.hint(hintMember, Vector.empty, fakeRun).exists(h => h.contains("def add(") && h.startsWith("members of fx.Marks near \"ad\":")), ErrorHints.hint(hintMember, Vector.empty, fakeRun).toString),
    check("hint for a wrong name")(ErrorHints.hint(hintName, Vector("usagesOf"), fakeRun).exists(_.contains("usagesOf")), ErrorHints.hint(hintName, Vector("usagesOf"), fakeRun).toString),
    check("unrelated error: no hint and no follow-up call")({
      val before = calls.size
      ErrorHints.hint(unrelated, Vector.empty, fakeRun).isEmpty && calls.size == before
    }),
    check("failed follow-up is no hint")(ErrorHints.hint(hintMember, Vector.empty, _ => None).isEmpty),
    check("hint is capped")(ErrorHints.cap((1 to 100).map(i => s"line number $i").mkString("\n")).length <= ErrorHints.MaxHintChars && ErrorHints.cap("x" * 900).length <= ErrorHints.MaxHintChars),
    check("api names from repl-init")(ErrorHints.apiNames("val a = 1\ndef usagesOf(x: String) = 1\nlazy val corpus = 2\n  def nested = 3\ncase class Doc(p: String)") == Vector("a", "usagesOf", "corpus", "Doc")),
    check("matcher: Map value called with ()")(ErrorHints.parse(applyErr) == Some(ErrorHints.Request.Applied("semanticIndex.symbols", "a Map")), ErrorHints.parse(applyErr).toString),
    check("matcher: Seq value called with ()")(ErrorHints.parse(applySeqErr) == Some(ErrorHints.Request.Applied("semanticIndex.occurrences", "a Seq")), ErrorHints.parse(applySeqErr).toString),
    check("hint for () on a value, with no REPL call")(applyHint.contains("semanticIndex.symbols is a Map, not a method: () calls its apply. Drop the () → semanticIndex.symbols") && applyCalls.isEmpty, applyHint.toString),
    check("E171 without () under the caret: no hint")(ErrorHints.parse(applyErr.replace("symbols()", "symbols(1)")).isEmpty, ""),
  )

  // ---- library types (TASTy from the test classpath; reflection fallback) ---------------------------------------
  val L = LibraryTypes
  def libLines(name: String): Vector[String] = D.libraryEntries(ix, name)
  def pagesOf(name: String, filter: String = ""): Vector[String] =
    Iterator.from(1).map(p => D.byName(ix, name, filter, p)).take(40).foldLeft((Vector.empty[String], true)) {
      case ((acc, true), page) => (acc :+ page, page.linesIterator.exists(_.startsWith("… +")))
      case (done, _) => done
    }._1
  def errorOf(receiver: String, member: String, tail: String = ""): String =
    s"scala-repl-bridge: Scala REPL evaluation failed:\n-- [E008] Not Found Error: ---\n2 |val x = y.$member\n  |        ^^^^^^^\n  |value $member is not a member of $receiver$tail"
  val tuple = D.byName(ix, "(String, Int)")
  val vectorPages = pagesOf("Vector")
  val vectorAll = libLines("Vector")
  val vectorBodies = vectorPages.map(p => lines(p).drop(1).filterNot(_.startsWith("…")))
  val toPages = pagesOf("Vector", "^[a-f]")
  val pathText = D.byName(ix, "os.Path")
  val symInfo = D.byName(ix, "scala.meta.internal.semanticdb.SymbolInformation")
  val symInfoReflect = L.byReflection(classOf[scala.meta.internal.semanticdb.SymbolInformation])
  val symInfoReflectNames = L.byReflection(classOf[scala.meta.internal.semanticdb.SymbolInformation], "^(displayName|withDisplayName)$")
  val javaPath = D.byName(ix, "java.nio.file.Path")
  val timestamp = D.byName(ix, "java.sql.Timestamp")
  val tupleErr = errorOf("(String, scala.meta.internal.semanticdb.SymbolInformation)", "startsWith")
  val vectorErr = errorOf("Vector[scala.meta.internal.semanticdb.TextDocument]", "get", ", but could be made available as an extension method.\n  |\n  |One of the following imports might fix the problem:")
  val pathErr = errorOf("os.Path", "lastModifiedMillis").replace("  |value", "  |                       value")
  val plusErr = errorOf("os.RelPath", "+", ", but could be made available as an extension method.")
  val unitErr = errorOf("Unit", "take")
  val stringErr = errorOf("String", "path")
  def hintOf(err: String): Option[String] = ErrorHints.hint(err, Vector.empty, fakeRun)

  val libChecks = Vector(
    check("tuple: type arguments fill the members")(lines(tuple).head.startsWith("scala.Tuple2[String, Int]#") && Vector("val _1: String", "val _2: Int", "def swap: (Int, String)").forall(lines(tuple).contains), tuple),
    check("tuple: _1 and _2 are kept, Tuple's match-type methods are not")(!tuple.contains("toIArray") && D.byName(ix, "scala.Tuple2").contains("val _1: T1"), tuple),
    check("tuple: constructor and companion")(lines(tuple).exists(_.startsWith("new(_1: String, _2: Int)")) && lines(tuple).exists(_.startsWith("def Tuple2.apply")), tuple),
    check("generic class: declared first, then inherited with origin")(lines(D.byName(ix, "Vector")).head.startsWith("scala.collection.immutable.Vector[A]#") && vectorAll.exists(_.startsWith("def map[B](f: A => B): Vector[B]")) && vectorAll.exists(_.contains("  // IterableOps")), D.byName(ix, "Vector")),
    check("generic class: arguments substitute class type parameters")(libLines("Vector[Int]").exists(_.startsWith("def map[B](f: Int => B): Vector[B]")) && libLines("Map[String, Int]").exists(_.startsWith("def get(key: String): Option[Int]")), libLines("Map[String, Int]").filter(_.contains("get")).toString),
    check("companion members are prefixed")(vectorAll.exists(_.startsWith("def Vector.empty")) && vectorAll.exists(_.startsWith("def Vector.from")), vectorAll.filter(_.contains("Vector.")).toString),
    check("noise is skipped: Any/Object members, boilerplate, synthetic, private")(!vectorAll.exists(l => l.startsWith("def hashCode") || l.startsWith("def getClass") || l.startsWith("def wait") || l.matches("^\\w+(?: val)? [^ (\\[:]*\\$.*")) && vectorAll.exists(_.contains("(using ClassTag[B])")), vectorAll.filter(_.contains("$")).toString),
    check("short names resolve among common packages")(D.byName(ix, "String").startsWith("java.lang.String#") && D.byName(ix, "Option").startsWith("scala.Option[A]#") && D.byName(ix, "Path").startsWith("os.Path#"), D.byName(ix, "Path").linesIterator.next()),
    check("Java class from classfile: params without names, statics under the companion")(lines(D.byName(ix, "String")).contains("def charAt(Int): Char") && lines(javaPath).contains("def getFileName(): Path") && libLines("java.nio.file.Path").exists(_.startsWith("def Path.of(String, String*): Path")), javaPath),
    check("os-lib class")(lines(pathText).head.startsWith("os.Path#") && lines(pathText).contains("def /(chunk: PathChunk): Path") && lines(pathText).contains("def segments: Iterator[String]"), pathText),
    check("Scala 2 pickle (scalameta SymbolInformation) through tasty-query")(lines(symInfo).contains("val displayName: String") && libLines("scala.meta.internal.semanticdb.SymbolInformation").contains("def withDisplayName(__v: String): SymbolInformation") && !symInfo.contains("[reflection]"), symInfo),
    check("reflection fallback renders Scala-ish signatures")(lines(symInfoReflect).head.endsWith("[reflection]") && lines(symInfoReflectNames).contains("def displayName: String") && lines(symInfoReflectNames).exists(_.matches("def withDisplayName\\((?:__v: )?String\\): SymbolInformation")), symInfoReflectNames),
    check("reflection also serves JDK modules outside java.base")(lines(timestamp).head.endsWith("[reflection]") && lines(timestamp).contains("def getNanos(): Int") && lines(timestamp).exists(_.contains("  // Date")), timestamp),
    check("describe(value): static view skips internal subclasses")(
      Seq(Vector(1, 2).getClass -> "scala.collection.immutable.Vector[A]#", java.nio.file.Path.of("/tmp").getClass -> "java.nio.file.Path#", ((x: Int) => x).getClass -> "scala.Function1",
        ("a", 1).getClass -> "scala.Tuple2", List(1).getClass -> "scala.collection.immutable.::", Nil.getClass -> "scala.collection.immutable.Nil.").forall { (c, head) =>
        D.byClass(ix, c.getName, runtime = Some(c)).startsWith(head)
      }, Seq(Vector(1, 2).getClass, java.nio.file.Path.of("/tmp").getClass, ((x: Int) => x).getClass, ("a", 1).getClass, List(1).getClass, Nil.getClass).map(c => D.byClass(ix, c.getName, runtime = Some(c)).linesIterator.next()).toString),
    check("unknown runtime class and name")(D.byName(ix, "Nope.Missing").startsWith("no class, trait or object matching") && D.byClass(ix, "nope.Missing").startsWith("no indexed or library type"), D.byName(ix, "Nope.Missing")),
    check("project types win over library names")(D.byName(ix, "Circle").contains("def area: Double") && !D.byName(ix, "Circle").contains("scala.Circle"), D.byName(ix, "Circle").linesIterator.next()),
    // pagination and filters
    check("library pages: 20 members and the exact next call")(vectorBodies.init.forall(_.size == 20) && lines(vectorPages.head).last == s"… +${vectorAll.size - 20}  describe(\"Vector\", page = 2)", lines(vectorPages.head).last),
    check("library pages concatenate to the full member list")(vectorBodies.flatten == vectorAll && vectorAll.distinct.size == vectorAll.size && vectorBodies.last.size <= 20 && !vectorPages.last.contains("… +"), vectorBodies.map(_.size).toString),
    check("library filter keeps the filter in the footer")(lines(toPages.head).last.contains("describe(\"Vector\", filter = \"^[a-f]\", page = 2)") && toPages.size > 1 && toPages.flatMap(p => lines(p).drop(1).filterNot(_.startsWith("…"))).size == D.libraryEntries(ix, "Vector", "^[a-f]").size, lines(toPages.head).last),
    check("library return-type filter")(D.libraryEntries(ix, "String", ":Boolean").nonEmpty && D.libraryEntries(ix, "String", ":Boolean").forall(_.contains("Boolean")) && D.libraryEntries(ix, "String", "^charAt$").size == 1, D.libraryEntries(ix, "String", ":Boolean").toString),
    check("inherited = false drops the parents")(!D.libraryEntries(ix, "Vector", inherited = false).exists(_.contains("  // ")) && D.libraryEntries(ix, "Vector", inherited = false).size < vectorAll.size, D.byName(ix, "Vector", inherited = false).linesIterator.next()),
    // type text
    check("parseType: tuples, generics, qualified names, functions, unions")(
      L.parseType("(String, Int)") == Some(L.Ty("scala.Tuple2", Vector("String", "Int"))) &&
        L.parseType("Vector[scala.meta.internal.semanticdb.TextDocument]") == Some(L.Ty("Vector", Vector("scala.meta.internal.semanticdb.TextDocument"))) &&
        L.parseType("Map[String, Vector[Int]]") == Some(L.Ty("Map", Vector("String", "Vector[Int]"))) &&
        L.parseType("os.Path") == Some(L.Ty("os.Path", Vector.empty)) && L.parseType("object fx.Marks") == Some(L.Ty("fx.Marks", Vector.empty)) &&
        L.parseType("Int => String") == Some(L.Ty("scala.Function1", Vector("Int", "String"))) &&
        L.parseType("A | B").isEmpty && L.parseType("").isEmpty && L.parseType("(Int)") == Some(L.Ty("Int", Vector.empty)), L.parseType("Map[String, Vector[Int]]").toString),
    // hints, with receivers and message tails taken from the census transcripts
    check("matcher keeps tuple and generic receivers")(
      ErrorHints.parse(tupleErr) == Some(ErrorHints.Request.Member("(String, scala.meta.internal.semanticdb.SymbolInformation)", "startsWith", false)) &&
        ErrorHints.parse(vectorErr) == Some(ErrorHints.Request.Member("Vector[scala.meta.internal.semanticdb.TextDocument]", "get", false)) &&
        ErrorHints.parse(pathErr) == Some(ErrorHints.Request.Member("os.Path", "lastModifiedMillis", false)), ErrorHints.parse(vectorErr).toString),
    check("hint for a tuple receiver names the element that has the member")(hintOf(tupleErr).exists(h => h.startsWith("(String, SymbolInformation) has no startsWith; _1: String does → x._1.startsWith") && h.contains("def startsWith(String): Boolean")), hintOf(tupleErr).toString),
    check("hint for a tuple: the element with the member, project types included")(
      hintOf(errorOf("(String, scala.meta.internal.semanticdb.SymbolOccurrence)", "range")).exists(_.contains("_2: SymbolOccurrence does → x._2.range")) &&
        hintOf(errorOf("(fx.Marks.Spans, fx.Circle)", "diameter")).exists(_.contains("_2: Circle does → x._2.diameter")),
      hintOf(errorOf("(String, scala.meta.internal.semanticdb.SymbolOccurrence)", "range")).toString),
    check("hint for a tuple: near names across elements, then the tuple's own fields")(
      hintOf(errorOf("(String, Int)", "startsWit")).exists(_.contains("x._1.startsWith")) &&
        hintOf(errorOf("(String, scala.meta.internal.semanticdb.SymbolOccurrence)", "uri")).exists(h => h.startsWith("members of (String, SymbolOccurrence) near") && h.contains("val _1: String")),
      hintOf(errorOf("(String, scala.meta.internal.semanticdb.SymbolOccurrence)", "uri")).toString),
    check("hint for Vector[TextDocument]")(hintOf(vectorErr).exists(h => h.startsWith("members of Vector[TextDocument] near \"get\":") && h.contains("def ")), hintOf(vectorErr).toString),
    check("hint for os.Path and String")(hintOf(pathErr).exists(_.startsWith("members of Path near")) && hintOf(stringErr).exists(h => h.startsWith("members of String near \"path\"") && h.contains("def charAt(Int): Char")), hintOf(stringErr).toString),
    check("hint for + on a non-String names string interpolation and toString, in one line")(
      hintOf(plusErr).contains("RelPath has no +: use s\"...$x...\" or x.toString + \"...\"") && hintOf(plusErr).exists(!_.contains("\n")) &&
        hintOf(errorOf("scala.meta.internal.semanticdb.SymbolInformation.Kind", "+")).exists(_.startsWith("SymbolInformation.Kind has no +")), hintOf(plusErr).toString),
    check("no + hint for String and numbers, and Unit keeps its own message")(
      Vector("String", "Int", "Double", "BigInt").forall(t => ErrorHints.local(ErrorHints.Request.Member(t, "+", false)).isEmpty) && ErrorHints.local(ErrorHints.Request.Member("Unit", "+", false)).isEmpty &&
        ErrorHints.local(ErrorHints.Request.Member("os.Path", "-", false)).isEmpty && ErrorHints.local(ErrorHints.Request.Member("fx.Marks", "+", true)).isEmpty),
    check("hint for Unit says the call returned nothing")(hintOf(unitErr).exists(_.startsWith("Unit has no members")), hintOf(unitErr).toString),
    check("library hints stay under the cap")(Vector(tupleErr, vectorErr, pathErr, plusErr, stringErr).flatMap(hintOf).forall(_.length <= ErrorHints.MaxHintChars)),
    check("near: close names win, own members when nothing is close")(
      L.near("Vector[Int]", "mapp").contains("def map[B]") && L.near("(Int, Int)", "uri").contains("val _1: Int") && L.near("Nope.Missing", "x").isEmpty, L.near("Vector[Int]", "mapp"))
  )
  // ---- extension methods and givens -------------------------------------------------------------------------------
  val E = Extensions
  E.sourceRoot.set(fixtureDir.toString)
  def texts(ls: Vector[E.Line]): Vector[String] = ls.map(_.text)
  def body(page: String): Vector[String] = lines(page).drop(1).filterNot(_.startsWith("…"))
  val scalaOps = "scala.meta.internal.semanticdb.Scala.*"
  // SemanticDB only (the fixture classes are hidden from TASTy), then TASTy over the fixture classes
  case class Views(span: Vector[String], stringDefault: Vector[String], stringImported: Vector[String], spanAll: Vector[String], circleAll: Vector[String], spanGivens: Vector[String])
  def views(): Views = Views(
    texts(E.section(ix, "fx.Span", Seq.empty)), texts(E.section(ix, "String", Seq.empty)), texts(E.section(ix, "String", Seq("fx.Syntax.*"))),
    texts(E.all(ix, "fx.Span", Seq.empty)), texts(E.all(ix, "fx.Circle", Seq.empty)), texts(E.allGivens(ix, "fx.Span", Seq.empty)))
  E.useTasty.set(false)
  val viaIndex = views()
  E.useTasty.set(true)
  val viaTasty = views()
  val opaqueTasty = texts(E.section(ix, "fx.Meters", Seq.empty))
  E.useTasty.set(false)
  val opaqueIdx = texts(E.section(ix, "fx.Meters", Seq.empty))
  E.useTasty.set(true)
  val spanPage = D.byName(ix, "Span")
  val spanNoInherited = D.byName(ix, "Span", inherited = false)
  val vectorLastPage = vectorPages.last
  val stringExtPages = Iterator.from(1).map(p => E.describeExt(ix, "String", "", p, Seq("fx.Syntax.*"))).take(60).foldLeft((Vector.empty[String], true)) {
    case ((acc, true), page) => (acc :+ page, page.linesIterator.exists(_.startsWith("… +")))
    case (done, _) => done
  }._1
  val stringExtAll = texts(E.all(ix, "String", Seq("fx.Syntax.*")))
  val extFilter = E.describeExt(ix, "String", "^to", 1, Seq("fx.Syntax.*"))
  val givensText = E.describeGivens(ix, "fx.Span", "", 1, Seq.empty)
  val warmSamples = { D.byName(ix, "Span"); (1 to 7).map { _ => val t0 = System.nanoTime; D.byName(ix, "Span"); (System.nanoTime - t0) / 1000000.0 }.sorted }
  val hintLength = ErrorHints.hint("-- Error ---\n  |value lenght is not a member of fx.Span", Vector.empty, fakeRun)
  val hintImport = ErrorHints.hint("-- Error ---\n  |value toTitl is not a member of String", Vector.empty, fakeRun)
  def has(v: Vector[String], prefix: String): Boolean = v.exists(_.startsWith(prefix))
  def spanChecks(label: String, v: Views): Vector[Check] = Vector(
    check(s"ext [$label]: companion extensions, block extensions and the given instance")(
      Vector("ext (s: Span) def length: Int  // fx.Span", "ext (s: Span) def shifted(by: Int): Span  // fx.Span", "ext (s: Span) def covers(i: Int): Boolean  // fx.Span", "given Show[Span]  // fx.Span").forall(v.span.contains), v.span.toString),
    check(s"ext [$label]: the typeclass's own syntax comes with its given")(has(v.span, "ext (a: Span) def show: String  // "), v.span.toString),
    check(s"ext [$label]: an extension in an object needs its import")(!v.stringDefault.exists(_.contains("toTitle")) && v.stringImported.contains("ext (s: String) def toTitle: String  // fx.Syntax"), v.stringImported.toString),
    check(s"ext [$label]: the all-scopes listing names the import for classpath-only lines")(
      v.spanAll.contains("ext (s: Span) def mid: Int  // RichSpan via Syntax.RichSpan  [import fx.Syntax.*]") && v.spanAll.exists(l => l.startsWith("ext [A](a: A) def prettyPrint") && l.endsWith("[import fx.Pretty.*]")) &&
        v.spanAll.exists(l => l.startsWith("ext (x: Span) def upper: String  // Label via Conversions.") && l.endsWith("[import fx.Conversions.given]")), v.spanAll.toString),
    check(s"ext [$label]: a typeclass-constrained generic extension needs an instance for the type")(!v.circleAll.exists(_.contains("prettyPrint")) && v.spanAll.exists(_.contains("prettyPrint")), v.circleAll.toString),
    check(s"givens [$label]: instances in every scope, with the import that brings them in")(
      v.spanGivens.contains("given Show[Span]  // fx.Span") && v.spanGivens.contains("given Pretty[Span]  // fx.Pretty") && has(v.spanGivens, "given Conversion[Span, Label]  // fx.Conversions  [import fx.Conversions.given]"), v.spanGivens.toString)
  )
  val extChecks = spanChecks("SemanticDB", viaIndex) ++ spanChecks("TASTy", viaTasty) ++ Vector(
    check("ext: an opaque type with extensions in its companion")(
      Vector(viaIndex, viaTasty).forall(_ => true) && opaqueIdx.contains("ext (m: Meters) def value: Double  // fx.Meters") && opaqueTasty.contains("ext (m: Meters) def value: Double  // fx.Meters") &&
        opaqueIdx.exists(_.startsWith("given Show[Meters]")) && opaqueTasty.exists(_.startsWith("given Show[Meters]")), opaqueIdx.toString + opaqueTasty.toString),
    check("ext: a Scala 2 implicit class from a library pickle (scalameta ScalaSymbolOps on String)")(
      texts(E.section(ix, "String", Seq(scalaOps))).exists(_.startsWith("ext (symbol: String) def isGlobal: Boolean  // ScalaSymbolOps via Scala.ScalaSymbolOps")) && !texts(E.section(ix, "String", Seq.empty)).exists(_.contains("isGlobal")),
      texts(E.section(ix, "String", Seq(scalaOps))).filter(_.contains("isGlobal")).toString),
    check("ext: default imports bring Predef conversions and CollectionConverters")(
      texts(E.section(ix, "String")).exists(_.startsWith("ext (x: String) def capitalize: String  // StringOps via Predef.augmentString")) && texts(E.section(ix, "Vector")).exists(_.contains("def asJava")), texts(E.section(ix, "Vector")).toString),
    check("ext: a member the type has itself is not repeated through a conversion")(!texts(E.section(ix, "Vector")).exists(_.startsWith("ext (it: IterableOnce[A]) def foreach")) && !texts(E.section(ix, "Vector")).exists(_.contains("IterableOnceExtensionMethods")), texts(E.section(ix, "Vector")).take(5).toString),
    check("ext: session imports are read from the REPL state")({
      E.setSessionImports(Seq("import fx.Syntax.*"))
      val seen = texts(E.section(ix, "String")).exists(_.contains("def toTitle"))
      E.setSessionImports(Seq.empty)
      seen && !texts(E.section(ix, "String")).exists(_.contains("def toTitle"))
    }),
    check("ext: import selectors: named, given, braces")(
      texts(E.section(ix, "String", Seq("fx.Syntax.toTitle"))).exists(_.contains("def toTitle")) && !texts(E.section(ix, "fx.Span", Seq("fx.Syntax.toTitle"))).exists(_.contains("def mid")) &&
        texts(E.section(ix, "String", Seq("fx.Syntax.{toTitle, second}"))).exists(_.contains("def toTitle")) &&
        !texts(E.section(ix, "fx.Span", Seq("fx.Conversions.*"))).exists(_.contains("def upper")) && texts(E.section(ix, "fx.Span", Seq("fx.Conversions.given"))).exists(_.contains("def upper")),
      texts(E.section(ix, "fx.Span", Seq("fx.Conversions.given"))).toString),
    check("ext: the SemanticDB heuristic reads the definition line and the enclosing block")(
      E.isExtensionSource(Vector("object O:", "  extension (s: String) def a: Int = 1", "  def b(s: String): Int = 2", "  extension (s: String)", "    def c: Int = 3", "    def d(k: Int): Int = k"), 1) &&
        !E.isExtensionSource(Vector("object O:", "  extension (s: String) def a: Int = 1", "  def b(s: String): Int = 2"), 2) &&
        E.isExtensionSource(Vector("object O:", "  extension (s: String)", "    def c: Int = 3", "    def d(k: Int): Int = k"), 3) && E.splitTail("[A](xs: List[A])(k: Int): Int").contains(("[A]", "(xs: List[A])", "(k: Int): Int")), ""),
    // describe output
    check("describe: the implicit-scope extension section follows the members, counted in the header")(
      lines(spanPage).head.contains("5 ext)") && lines(spanPage).contains("ext (s: Span) def length: Int  // fx.Span") && lines(spanPage).indexOf("ext (s: Span) def length: Int  // fx.Span") > lines(spanPage).indexOf("def Span.apply(from: Int, to: Int): Span"), spanPage),
    check("describe: one footer line names the classpath-wide call, on the last page only")(
      lines(spanPage).last == "… ext: describeExt(\"Span\")" && lines(spanPage).count(_.contains("describeExt")) == 1 &&
        !lines(vectorPages.head).exists(_.contains("describeExt")) && lines(vectorLastPage).last == "… ext: describeExt(\"Vector\")", lines(vectorLastPage).takeRight(3).toString),
    check("describe: declared-only views have no extension section and no footer")(!spanNoInherited.contains("ext (") && !spanNoInherited.contains("describeExt"), spanNoInherited),
    check("describe: a return-type filter reaches the extension lines")(D.entries(ix, Vector("fx/Span#"), ":Boolean").exists(_.startsWith("ext (s: Span) def covers")), D.entries(ix, Vector("fx/Span#"), ":Boolean").toString),
    check("describe: default describe stays under 50 ms when warm")(warmSamples(warmSamples.size / 2) < 50.0, warmSamples.toString),
    // describeExt
    check("describeExt: counts per scope in the header, no ext footer")(
      lines(E.describeExt(ix, "fx.Span", "", 1, Seq.empty)).head.matches("ext of Span  \\(\\d+ implicit, 0 imported, \\d+ classpath\\)") && !E.describeExt(ix, "fx.Span", "", 1, Seq.empty).contains("… ext:"), E.describeExt(ix, "fx.Span", "", 1, Seq.empty)),
    check("describeExt: pages are 20 lines, concatenate to the full list, and name the exact next call")(
      stringExtPages.size > 2 && stringExtPages.init.forall(p => body(p).size == 20) && stringExtPages.flatMap(body) == stringExtAll &&
        lines(stringExtPages.head).last == s"… +${stringExtAll.size - 20}  describeExt(\"String\", page = 2)", stringExtPages.map(body(_).size).toString),
    check("describeExt: the filter applies and stays in the footer")(
      body(extFilter).forall(_.contains(" def to")) && body(extFilter).nonEmpty && lines(extFilter).last.contains("describeExt(\"String\", filter = \"^to\", page = 2)"), extFilter),
    check("describeExt and describeGivens: unknown types are reported")(E.describeExt(ix, "Nope.Missing").startsWith("no class, trait or object matching") && E.describeGivens(ix, "Nope.Missing").startsWith("no class"), E.describeExt(ix, "Nope.Missing")),
    check("describeGivens: header and lines")(lines(givensText).head.startsWith("given of Span  (") && lines(givensText).contains("given Show[Span]  // fx.Span"), givensText),
    check("describeExt: the first classpath scan is measured and reused")({
      val before = E.classpathScan
      val again = E.describeExt(ix, "fx.Span", "", 1, Seq.empty)
      before._2 > 0 && E.classpathScan == before && again.nonEmpty
    }, E.classpathScan.toString),
    // hints
    check("hint: a wrong member also names the near extension method in implicit scope")(hintLength.exists(h => h.startsWith("members of fx.Span near \"lenght\":") && h.contains("ext (s: Span) def length: Int  // fx.Span")), hintLength.toString),
    check("hint: an extension that exists only behind a missing import says which import")(
      hintImport.exists(h => h.contains("ext (s: String) def toTitle: String  // fx.Syntax  [import fx.Syntax.*]")) && hintImport.forall(_.length <= ErrorHints.MaxHintChars), hintImport.toString),
    check("hint: no extension line when the type is unknown or the name is far")(
      D.near(ix, "nope.Missing", "zzzz").isEmpty && !D.near(ix, "fx.Span", "qqqqqqq").contains("ext (")),
    check("ext: never throws on odd input")(Vector("", "A | B", "(Int, String)", "Int => Int", "fx.Span", "Vector[fx.Span]").forall(t => scala.util.Try(E.section(ix, t)).isSuccess))
  )
  val checks = baseChecks ++ libChecks ++ extChecks
  val failed = checks.filter(_.failure.isDefined)
  checks.foreach(c => println(s"${if c.failure.isEmpty then "PASS" else "FAIL"} ${c.name}"))
  failed.foreach(c => println(s"--- ${c.name}\n${c.failure.getOrElse("")}"))
  println(s"${checks.size - failed.size}/${checks.size} passed")
  os.remove.all(out)
  if failed.nonEmpty then sys.exit(1)