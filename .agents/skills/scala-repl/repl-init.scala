import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}
import io.circe.Json
import io.circe.generic.auto.*

val semanticProjectRoot = java.nio.file.Paths.get(".").toAbsolutePath.normalize().toString
lazy val semanticIndex = SemanticIndex.fromProject(semanticProjectRoot)
lazy val analyzer = com.github.mercurievv.scalasemantic.analysis.Analyzer(semanticIndex, None, None)

def findSymbols(regex: String): Vector[scala.meta.internal.semanticdb.SymbolInformation] =
  val rx = regex.r
  semanticIndex.symbols.valuesIterator.filter(i => rx.findFirstIn(i.displayName).isDefined).toVector

lazy val repoDirs = os.list(os.Path(semanticProjectRoot)).filter(os.isDir).map(_.last)
def withRepo(uri: String): String =
  repoDirs.find(r => os.exists(os.Path(semanticProjectRoot) / r / os.RelPath(uri))).fold(uri)(r => s"$r/$uri")

// occurrencesOf holds one copy per Mill output dir; keep one per (uri, symbol, start line, start char, role)
def occurrencesOfDistinct(sym: String) =
  semanticIndex.occurrencesOf(sym).toVector.distinctBy((uri, o) =>
    (uri, o.symbol, o.range.map(r => (r.startLine, r.startCharacter)), o.role.toString))

def usagesOf(regex: String, limit: Int = 50, worktrees: Boolean = false): Vector[String] =
  findSymbols(regex).flatMap { i =>
    occurrencesOfDistinct(i.symbol).map((uri, o) => (withRepo(uri), o, i))
  }.filter((p, _, _) => worktrees || !p.startsWith("worktrees/"))
    .map((p, o, i) => s"$p:${o.range.fold(0)(_.startLine + 1)} ${o.role} ${i.displayName}")
    .take(limit)

case class Doc(path: String, lines: Vector[String])
// every text/config file under the root (git worktrees excluded), read once; filter with plain Scala
lazy val corpus: Vector[Doc] =
  val skipDirs = Set(".git", "target", "node_modules", ".bsp", ".idea", ".metals", ".bloop", ".repl-session", "out")
  val textExts = Set("scala", "sc", "sbt", "java", "conf", "yml", "yaml", "json", "properties", "md", "xml", "sh", "txt", "tf", "sql", "toml")
  val root = os.Path(semanticProjectRoot)
  os.walk.stream(root, skip = p => skipDirs(p.last) || (p.last == "worktrees" && p / os.up == root)).toArray.iterator
    .filter(f => os.isFile(f) && textExts(f.ext) && os.size(f) < 2000000)
    .map(f => Doc(f.relativeTo(root).toString, Try(os.read.lines(f).toVector).getOrElse(Vector.empty)))
    .toVector

val definitionsByPath = scala.collection.mutable.Map.empty[String, Vector[(Int, String)]]
// nearest definition at or above a 1-based line of an indexed Scala file, as Owner.name; feed the name to usagesOf
def enclosing(path: String, line: Int): Option[String] =
  val defs = definitionsByPath.getOrElseUpdate(path, {
    val rest = path.substring(path.indexOf('/') + 1)
    semanticIndex.document(rest).orElse(semanticIndex.document(path)).toVector.flatMap(_.occurrences)
      .filter(o => o.role.toString == "DEFINITION" && (o.symbol.endsWith(".") || o.symbol.endsWith("#")) && !semanticIndex.isLocal(o.symbol) && o.range.isDefined)
      .map(o => (o.range.get.startLine + 1, o.symbol)).sortBy(_._1)
  })
  defs.takeWhile(_._1 <= line).lastOption.map { (_, s) =>
    val owner = semanticIndex.displayName(semanticIndex.owner(s))
    if owner.isEmpty then semanticIndex.displayName(s) else s"$owner.${semanticIndex.displayName(s)}"
  }

def searchText(regex: String, limit: Int = 60, pathPrefix: String = "", exts: Set[String] = Set.empty): Vector[String] =
  val rx = regex.r
  corpus.iterator
    .filter(d => d.path.startsWith(pathPrefix) && (exts.isEmpty || exts(d.path.split('.').last)))
    .flatMap(d => d.lines.iterator.zipWithIndex.collect { case (l, i) if rx.findFirstIn(l).isDefined =>
      val in = if d.path.endsWith(".scala") then enclosing(d.path, i + 1).fold("")(e => s" [in $e]") else ""
      s"${d.path}:${i + 1}:$in ${l.trim.take(160)}" })
    .take(limit).toVector

// numbered lines of the file whose path ends with pathEnd
def show(pathEnd: String, from: Int = 1, to: Int = Int.MaxValue): Unit =
  corpus.filter(_.path.endsWith(pathEnd)).foreach { d =>
    println(s"## ${d.path}")
    d.lines.zipWithIndex.slice(from - 1, to).foreach((l, i) => println(s"${i + 1}: $l"))
  }

// Declarations matching `regex` in one dense call: where each is defined, its owner, and how widely it is used.
// Print this before any file; a whole annotated file costs about as much as one extra evaluation.
def brief(regex: String, limit: Int = 40, includePackages: Boolean = false): String =
  val rx = regex.r
  semanticIndex.symbols.valuesIterator
    .filter(i => semanticIndex.isGlobal(i.symbol) && !semanticIndex.isPackage(i.symbol))
    .filter(i => includePackages || semanticIndex.isMethod(i.symbol) || semanticIndex.isType(i.symbol) || semanticIndex.isTerm(i.symbol))
    .filter(i => rx.findFirstIn(semanticIndex.ownerChain(i.symbol).map(semanticIndex.displayName).mkString(".")).isDefined)
    .flatMap { i =>
      occurrencesOfDistinct(i.symbol).find((_, o) => o.role.toString == "DEFINITION").map { (uri, o) =>
        val path = withRepo(uri)
        val line = o.range.fold(0)(_.startLine + 1)
        val uses = occurrencesOfDistinct(i.symbol).count((_, o) => o.role.toString != "DEFINITION")
        val chain = semanticIndex.ownerChain(i.symbol).map(semanticIndex.displayName).filter(_.nonEmpty).takeRight(2).mkString(".")
        val decl = corpus.find(_.path == path).flatMap(_.lines.lift(line - 1)).map(_.trim.take(110)).getOrElse("")
        s"$path:$line  $decl  [$chain] uses=$uses"
      }
    }
    .filterNot(_.startsWith("worktrees/"))
    .toVector.distinct.sorted.take(limit).mkString("\n")

// The source of one declaration, numbered, cut at the end of the block: the targeted alternative to a whole file.
def bodyOf(name: String, maxLines: Int = 80): String =
  val rx = Try(name.r).toOption
  def qualified(i: scala.meta.internal.semanticdb.SymbolInformation): String =
    // ownerChain returns the full chain including the symbol itself: graphx.ui.common.CanvasOps.transition
    semanticIndex.ownerChain(i.symbol).map(semanticIndex.displayName).filter(_.nonEmpty).mkString(".")
  val candidates = semanticIndex.symbols.valuesIterator
    .filter(i => semanticIndex.isGlobal(i.symbol))
    .filter(i => i.displayName == name || qualified(i) == name || qualified(i).endsWith("." + name)
                 || rx.exists(_.findFirstIn(qualified(i)).isDefined))
    .toVector
  val chosen = candidates.sortBy(i => (if i.displayName == name then 0 else 1, i.symbol.length)).headOption
  chosen.flatMap { i =>
    occurrencesOfDistinct(i.symbol).find((_, o) => o.role.toString == "DEFINITION").flatMap { (uri, o) =>
      o.range.map { r =>
        val path = withRepo(uri)
        val all = Try(os.read.lines(os.Path(semanticProjectRoot) / os.RelPath(path))).getOrElse(Vector.empty)
        val start = r.startLine
        val indent = all.lift(start).fold(0)(_.takeWhile(_ == ' ').length)
        val end = (start + 1 until math.min(all.size, start + maxLines))
          .find(j => all(j).trim.nonEmpty && all(j).takeWhile(_ == ' ').length <= indent)
          .getOrElse(math.min(all.size, start + maxLines))
        val numbered = (start until end).map(j => s"${j + 1}: ${all(j)}").mkString("\n")
        s"## $path:$start-$end  ${i.displayName}\n$numbered"
      }
    }
  }.getOrElse(s"(no global declaration matching '$name')")

// Several files, numbered and capped, in one call. Use when the target is known; prefer brief() to find targets.
def srcs(paths: Seq[String], maxLinesPerFile: Int = 160): String =
  paths.flatMap { p =>
    val hit = corpus.find(d => d.path == p).orElse(corpus.find(d => d.path.endsWith(p)))
    hit.map { d =>
      s"## ${d.path} (${d.lines.size} lines, first $maxLinesPerFile shown)\n" +
        d.lines.take(maxLinesPerFile).zipWithIndex.map((l, i) => s"${i + 1}: $l").mkString("\n")
    }.orElse(Some(s"## $p: (not found in the corpus)"))
  }.mkString("\n\n")

// Callable members of a project class, trait or object as compact signatures: one per line, 20 per page, footer = the exact next call.
// describe("Marks"); describe("Marks", filter = ":Option"); describe("Marks", page = 2); describe(someValue).
// Library types too (TASTy/reflection from the REPL classpath): describe("os.Path"), describe("(String, Int)"), describe(Vector(1)); first library lookup ~1 s.
def describe[T](target: T, filter: String = "", page: Int = 1, inherited: Boolean = true)(using ct: scala.reflect.ClassTag[T]): String =
  target match
    case name: String => TypeDescription.byName(semanticIndex, name, filter, page, inherited)
    case value =>
      val cls = if ct.runtimeClass == classOf[Object] then Option(value).fold(ct.runtimeClass)(_.getClass) else ct.runtimeClass
      TypeDescription.byClass(semanticIndex, cls.getName, filter, page, inherited, Some(cls))
// extension methods and given instances for a type, beyond what describe lists (implicit and imported scope are in describe already):
// every scope, classpath-wide scan on first use. describeExt("String"); describeExt("Vector", filter = "^as"); describeGivens("Span").
def describeExt[T](target: T, filter: String = "", page: Int = 1)(using ct: scala.reflect.ClassTag[T]): String =
  Extensions.describeExt(semanticIndex, typeNameOf(target, ct), filter, page)
def describeGivens[T](target: T, filter: String = "", page: Int = 1)(using ct: scala.reflect.ClassTag[T]): String =
  Extensions.describeGivens(semanticIndex, typeNameOf(target, ct), filter, page)
def typeNameOf[T](target: T, ct: scala.reflect.ClassTag[T]): String = target match
  case name: String => name
  case value => LibraryTypes.staticView(if ct.runtimeClass == classOf[Object] then Option(value).fold(ct.runtimeClass)(_.getClass) else ct.runtimeClass).getName
Extensions.sourceRoot.set(semanticProjectRoot)
// the same for exact SemanticDB symbols (space-separated), e.g. describeSym("graphx/ui/common/Marks.")
def describeSym(symbol: String, filter: String = "", page: Int = 1, inherited: Boolean = true): String =
  TypeDescription.bySymbols(semanticIndex, symbol, filter, page, inherited)

// Answer-shaped code navigation over the SemanticDB index (queries.scala): one call per question, one short line per item
// (path:line in Owner.method), no source text, "+N more: <exact next call>" when capped. A name is a short name, Owner.member, a qualified
// name or a full SemanticDB symbol; several matches give one candidate line. Results are typed Vectors: .main / .test / .byModule / .map.
lazy val nav = Nav(semanticIndex, withRepo, p => Try(os.read.lines(os.Path(semanticProjectRoot) / os.RelPath(p)).toVector).toOption, analyzer)
def members(name: String, filter: String = "", inherited: Boolean = false, show: Int = 30): Qr[Sig] = nav.members(name, filter, inherited, show)
def enumCases(name: String, show: Int = 40): Qr[Case] = nav.enumCases(name, show)
def fields(name: String, show: Int = 40): Qr[Field] = nav.fields(name, show)
def callersOf(name: String, depth: Int = 1, scope: String = "all", show: Int = 30): Qr[Caller] = nav.callersOf(name, depth, scope, show)
def callPath(from: String, to: String, maxDepth: Int = 8, tests: Boolean = false, show: Int = 30): Qr[Step] = nav.callPath(from, to, maxDepth, tests, show)
def refCounts(name: String, show: Int = 40): Qr[RefCount] = nav.refCounts(name, show)
def testsReferencing(first: String, more: String*): Qr[TestHit] = nav.testsReferencing(first +: more)
def testsReferencing(names: Seq[String], show: Int): Qr[TestHit] = nav.testsReferencing(names, show)
def subtypes(name: String, transitive: Boolean = true, show: Int = 30): Qr[Sub] = nav.subtypes(name, transitive, show)
def supertypes(name: String, show: Int = 30): Qr[Sub] = nav.supertypes(name, show)
def whereIs(name: String, show: Int = 30): Qr[Def] = nav.whereIs(name, show)

// matches with surrounding lines, grouped per file
def ctx(regex: String, pathPrefix: String = "", before: Int = 2, after: Int = 3, limit: Int = 20, exts: Set[String] = Set.empty): Unit =
  val rx = regex.r
  corpus.iterator
    .filter(d => d.path.startsWith(pathPrefix) && (exts.isEmpty || exts(d.path.split('.').last)))
    .flatMap(d => d.lines.zipWithIndex.collect { case (l, i) if rx.findFirstIn(l).isDefined => (d, i) })
    .take(limit)
    .foreach { (d, i) =>
      println(s"## ${d.path}:${i + 1}")
      (math.max(0, i - before) to math.min(d.lines.size - 1, i + after)).foreach(j => println(s"${j + 1}: ${d.lines(j)}"))
    }

def mdFiles(pathPrefix: String = ""): Vector[String] =
  corpus.iterator
    .filter(d => d.path.endsWith(".md") && d.path.startsWith(pathPrefix))
    .map(_.path)
    .toVector
    .sorted

def mdDocument(path: String): MarkdownNavigation.Document =
  MarkdownNavigation.loadDocument(semanticProjectRoot, path) match
    case Right(doc) => doc
    case Left(error) if !path.contains("/") && !path.contains("\\") =>
      val matches = corpus.iterator
        .filter(d => d.path.endsWith(s"/$path") && d.path.endsWith(".md"))
        .map(_.path)
        .toVector
        .distinct
      matches match
        case Vector(docPath) =>
          MarkdownNavigation.loadDocument(semanticProjectRoot, docPath)
            .fold(message => throw new IllegalArgumentException(message), identity)
        case Vector() => throw new IllegalArgumentException(error)
        case _ => throw new IllegalArgumentException(s"Markdown path is ambiguous; use a repo-relative path: $path")
    case Left(error) => throw new IllegalArgumentException(error)

def mdVisibleLines(doc: MarkdownNavigation.Document): Vector[(Int, String)] =
  MarkdownNavigation.visibleLines(doc.lines)

def mdPlainText(text: String): String =
  MarkdownNavigation.plainText(text)

def mdHeadings(path: String): Vector[MarkdownNavigation.Heading] =
  mdDocument(path).headings

def mdFindHeader(path: String, title: String): Option[MarkdownNavigation.Section] =
  mdDocument(path).findHeader(title)

def mdSearchHeadings(regex: String, pathPrefix: String = "", limit: Int = 50): Vector[MarkdownNavigation.Heading] =
  val rx = regex.r
  mdFiles(pathPrefix).iterator
    .flatMap(mdHeadings)
    .filter(h => rx.findFirstIn(h.title).isDefined)
    .take(limit)
    .toVector

def mdLinks(path: String): Vector[MarkdownNavigation.Link] =
  mdDocument(path).links

def mdResolveLocalLink(sourcePath: String, target: String): Option[String] =
  MarkdownNavigation.resolveLocalLink(semanticProjectRoot, sourcePath, target)

def mdExcerpt(path: String, maxChars: Int = 1200, section: String = ""): String =
  val doc = mdDocument(path)
  MarkdownNavigation.excerpt(doc.path, doc.lines, maxChars, section)

def mdCreate(path: String, content: String): Either[String, MarkdownNavigation.Document] =
  MarkdownNavigation.createDocument(semanticProjectRoot, path, content)

def mdReplaceUnique(path: String, anchor: String, replacement: String): Either[String, MarkdownNavigation.Document] =
  MarkdownNavigation.replaceUnique(semanticProjectRoot, path, anchor, replacement)

// Markdown navigation and typed build/test (mdbuild.scala): compact rows, one line each, "+N more: <exact call>" when capped, .json for programs.
// Use these instead of reading, grepping or tailing .md files and instead of raw mill output.
lazy val mdCorpusDocs: Vector[(String, Vector[String])] = corpus.iterator.filter(_.path.endsWith(".md")).map(d => (d.path, d.lines)).toVector
def mdScope(pathPrefix: String): Vector[(String, Vector[String])] =
  mdCorpusDocs.filter((p, _) => p.startsWith(pathPrefix) && (pathPrefix.startsWith(".") || !p.split('/').exists(_.startsWith("."))))
def qlit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
// heading tree, one line each: level, title, line range, size; mdOutline("docs/decisions.md", maxLevel = 2)
def mdOutline(path: String, maxLevel: Int = 3, show: Int = 30): Qr[MdNav.MdHead] = { val d = mdDocument(path); MdNav.outline(d.path, d.lines, maxLevel, show) }
// one section: heading text (exact, else regex) -> body to the first nested heading, nested titles as a note; mdSection("ARCHITECTURE.md", "Modules", show = 60, nested = true); width = n cuts long lines (default 240)
def mdSection(path: String, heading: String, show: Int = 40, nested: Boolean = false, width: Int = 240): Qr[MdNav.MdLine] = { val d = mdDocument(path); MdNav.section(d.path, d.lines, heading, show, nested, width) }
// the last n sections of an append-only log with their first lines (entry level = the commonest H2/H3, or level = 2)
def mdRecent(path: String, n: Int = 3, lines: Int = 2, level: Int = 0): Qr[MdNav.MdEntry] = { val d = mdDocument(path); MdNav.recent(d.path, d.lines, n, lines, level) }
// matches as path:line in "Section title" over the Markdown files (hidden dirs skipped unless the prefix starts with a dot); replaces grepping .md
def mdFind(regex: String, pathPrefix: String = "", show: Int = 30, snippet: Boolean = true): Qr[MdNav.MdHit] =
  MdNav.find(mdScope(pathPrefix), regex, show, snippet, n => s"mdFind(${qlit(regex)}, pathPrefix = ${qlit(pathPrefix)}, show = $n)")
// which Markdown files link to a file: path:line in "Section"; mdLinksTo("docs/user-stories/001-drill-down-through-layers.md")
def mdLinksTo(target: String, pathPrefix: String = "", show: Int = 30): Qr[MdNav.MdBack] =
  MdNav.linksTo(mdScope(pathPrefix), target, (src, t) => MarkdownNavigation.resolveLocalLink(semanticProjectRoot, src, t), show, n => s"mdLinksTo(${qlit(target)}, pathPrefix = ${qlit(pathPrefix)}, show = $n)")

// mill --no-daemon in the background, one at a time; a call returns within waitSec (default 50, max 55): "still running" = call the same function again.
// The full output stays in .repl-session/build-last.log; the result is the status line plus errors/failures only.
lazy val builds = Builds(BuildRunner(os.Path(semanticProjectRoot), invocationLog = Some(os.Path(semanticProjectRoot) / ".repl-session" / "mill-invocations.log")), semanticProjectRoot, f => corpus.find(_.path.endsWith("/" + f)).map(_.path), os.Path(semanticProjectRoot) / ".repl-session")
// compile one module (ui.common, ui/common, ui.common.test): "ok" or errors as path:line: message (deduplicated, capped)
def compile(module: String, show: Int = 15, waitSec: Int = 50): Qr[Mb.BuildRow] = builds.compile(module, show, waitSec)
// run a module's tests (only = a suite glob for testOnly): passed/failed/ignored counts, failed tests as path:line Suite.test: first assertion line
def test(module: String, only: String = "", show: Int = 10, waitSec: Int = 50): Qr[Mb.BuildRow] = builds.test(module, only, show, waitSec)
// test suites of a module without running: path:line Suite N tests (literal test("...") calls; names = true lists them)
def testsOf(module: String, names: Boolean = false, show: Int = 40): Qr[Mb.SuiteRow] = Mb.testsOf(corpus.iterator.map(d => (d.path, d.lines)).toVector, module, names, show)
def cancelBuilds(): String = builds.cancel()

// run an external command (git, gh, aws, az, psql, sbt) and return exit code + output; no temp files or sleeps
val shAlternatives: Map[String, String] = Map(
  "grep" -> "corpus/searchText/ctx/usagesOf", "rg" -> "corpus/searchText/ctx/usagesOf", "find" -> "corpus or os.walk",
  "cat" -> "os.read / show", "head" -> "os.read.lines(...).take", "tail" -> "os.read.lines(...).takeRight", "ls" -> "os.list",
  "sed" -> "Scala String/collection ops", "awk" -> "Scala collections", "jq" -> "decodeAs[T](...) / parseJson(...)", "python" -> "Scala + circe", "python3" -> "Scala + circe",
  "curl" -> "requests", "sleep" -> "buildResult(waitSec)", "bash" -> "Scala", "sh" -> "Scala", "echo" -> "println", "wc" -> "Scala collections")
def sh(cmd: String*): String = shT(55, cmd*)
def shT(timeoutSec: Int, cmd: String*): String =
  shAlternatives.get(cmd.headOption.fold("")(c => c.split('/').last)) match
    case Some(alt) => s"refused: ${cmd.head} has a Scala alternative: $alt"
    case None => shRun(timeoutSec, cmd*)
def shRun(timeoutSec: Int, cmd: String*): String =
  Try(os.proc(cmd).call(cwd = os.Path(semanticProjectRoot), check = false, stderr = os.Pipe, timeout = timeoutSec * 1000L)) match
    case scala.util.Success(r) => s"exit=${r.exitCode}\n${r.out.text()}"
    case scala.util.Failure(e) => s"failed: ${e.getClass.getSimpleName} (timeout=${timeoutSec}s)"

// typed JSON: decodeAs[List[(version: String, success: Boolean)]](text); case classes and named tuples both work; use parseJson(text).hcursor for untyped access
def decodeAs[T: io.circe.Decoder](s: String): T = io.circe.parser.decode[T](s).fold(throw _, identity)
def parseJson(s: String): Json = io.circe.parser.parse(s).fold(throw _, identity)

// file content at another revision, and diffs between revisions
def gitShow(rev: String, path: String): String = sh("git", "--no-pager", "show", s"$rev:$path")
def gitDiff(a: String, b: String, path: String = ""): String =
  sh(("git" +: "--no-pager" +: "diff" +: a +: b +: (if path.isEmpty then Nil else Seq("--", path)))*)

// long build in the background (eval limit is 60 s): build("sbt","-batch","Test/compile") then buildResult() until it returns a result
var buildJob: Option[scala.concurrent.Future[String]] = None
def build(cmd: String*): Unit =
  buildJob = Some(scala.concurrent.Future {
    val r = os.proc(cmd).call(cwd = os.Path(semanticProjectRoot), check = false, stderr = os.Pipe, timeout = 3600000L)
    (s"exit=${r.exitCode}" +: r.out.lines().filter(l => l.contains("[error]") || l.contains("[success]"))).take(60).mkString("\n")
  }(scala.concurrent.ExecutionContext.global))
def buildResult(waitSec: Int = 50): String =
  buildJob.fold("no build started")(j => Try(scala.concurrent.Await.result(j, scala.concurrent.duration.Duration(waitSec, "s"))).getOrElse("still running"))

// saved knowledge, kept in .repl-session/ of the root. A helper is a top-level definition (def, val, object, class, named given)
// from an evaluation that compiled; saveHelper copies that source, and the bridge loads it at every REPL start (a broken one is skipped and listed).
def saveHelper(name: String, purpose: String): String =
  val root = java.nio.file.Path.of(semanticProjectRoot)
  Knowledge.save(Knowledge.stateDirectory(root), Knowledge.definitionsFile(root), name, purpose)
def helpers(): String =
  val root = java.nio.file.Path.of(semanticProjectRoot)
  Knowledge.list(Knowledge.stateDirectory(root), Knowledge.reportFile(root))
def dropHelper(name: String): String = Knowledge.drop(Knowledge.stateDirectory(java.nio.file.Path.of(semanticProjectRoot)), name)
// a located fact: note("tokens refresh in X.refresh", "src/X.scala:42"); the cited files' sha-256 are stored, a changed file marks the note STALE
def note(text: String, refs: String*): String =
  val root = java.nio.file.Path.of(semanticProjectRoot)
  Notes.add(root, Knowledge.stateDirectory(root).resolve("notes.jsonl"), text, refs)
def notes(filter: String = "", prune: Boolean = false): String =
  val root = java.nio.file.Path.of(semanticProjectRoot)
  Notes.list(root, Knowledge.stateDirectory(root).resolve("notes.jsonl"), filter, prune)

println(s"SemanticDB project root=$semanticProjectRoot")
println("SCALA_REPL_READY")