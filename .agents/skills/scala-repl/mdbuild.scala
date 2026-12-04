import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}
import io.circe.Json

// Markdown navigation rows and typed build/test results (docs/benchmark/typed-footprint-results.md, round 7).
// Pure parts (MdNav, Mb) take lines and raw Mill output and return Qr rows (queries.scala), so tests/MdBuildTests.scala
// checks them on fixtures; BuildRunner is the one process boundary (mill --no-daemon, one job at a time, never blocks a call
// longer than waitSec). repl-init.scala exposes the functions as top-level defs: mdOutline, mdSection, mdRecent, mdFind,
// mdLinksTo, compile, test, testsOf.

/** Markdown: heading trees, one section, the newest sections of a log, matches by section, backlinks. */
object MdNav:
  final case class Sec(path: String, level: Int, title: String, from: Int, to: Int, chars: Int, bodyFrom: Int, firstChild: Int)

  def size(n: Int): String = if n < 1000 then n.toString else s"${n / 1000}.${(n % 1000) / 100}K"
  def cut(s: String, n: Int): String = if s.length <= n then s else s.take(n - 1).trim + "…"

  private def trimmedEnd(lines: Vector[String], from: Int, next: Int): Int =
    Iterator.iterate(next)(_ - 1).takeWhile(_ > from).find(i => lines(i - 1).trim.nonEmpty).getOrElse(from)

  /** every heading with its line range (up to the line before the next heading of the same or a higher level, trailing blanks cut) and size */
  def sections(path: String, lines: Vector[String]): Vector[Sec] =
    val hs = MarkdownNavigation.headings(path, lines)
    hs.zipWithIndex.map { (h, i) =>
      val later = hs.drop(i + 1)
      val next = later.find(_.level <= h.level).map(_.line - 1).getOrElse(lines.size)
      val to = trimmedEnd(lines, h.line, next)
      val atx = lines.lift(h.line - 1).exists(_.trim.startsWith("#"))
      val bodyFrom = h.line + (if atx then 1 else 2)
      val child = later.headOption.filter(_.line <= to).map(_.line).getOrElse(to + 1)
      Sec(path, h.level, h.title, h.line, to, lines.slice(h.line - 1, to).map(_.length + 1).sum, bodyFrom, child)
    }

  final case class MdHead(s: Sec, base: Int) extends Row:
    def row: Json = jobj("level" -> jint(s.level), "title" -> jstr(s.title), "from" -> jint(s.from), "to" -> jint(s.to), "chars" -> jint(s.chars), "at" -> jstr(s"${s.path}:${s.from}"))
    override def toString: String = s"${"  " * math.max(0, s.level - base)}${"#" * s.level} ${MdNav.cut(s.title, 80)}  L${s.from}-${s.to}  ${size(s.chars)}"

  /** the heading tree: level, title, line range, size in chars; one line each, capped at show lines */
  def outline(path: String, lines: Vector[String], maxLevel: Int, show: Int): Qr[MdHead] =
    val all = sections(path, lines)
    val shown = all.filter(_.level <= maxLevel)
    val base = shown.map(_.level).minOption.getOrElse(1)
    val title = s"${path}  ${lines.size} lines, ${size(lines.map(_.length + 1).sum)} chars, ${all.size} sections" + (if shown.size < all.size then s" (${shown.size} to level ${maxLevel})" else "")
    new Qr(shown.map(MdHead(_, base)), title, if shown.isEmpty then "(no headings)" else "", show, n => s"mdOutline(\"${path}\", maxLevel = ${maxLevel}, show = ${n})")

  final case class MdLine(path: String, line: Int, text: String) extends Row:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "text" -> jstr(text))
    override def toString: String = text

  private def pick(secs: Vector[Sec], query: String): Either[String, Sec] =
    val q = MarkdownNavigation.plainText(query)
    val exact = secs.filter(_.title.equalsIgnoreCase(q))
    val found =
      if exact.nonEmpty then exact
      else Try(("(?i)" + query).r).toOption.fold(Vector.empty[Sec])(rx => secs.filter(s => rx.findFirstIn(s.title).isDefined))
    found match
      case Vector(one) => Right(one)
      case Vector() => Left(s"no heading matches '${query}'; headings: " + secs.take(8).map(s => s"\"${s.title}\"").mkString(", ") + (if secs.size > 8 then s", +${secs.size - 8} more (mdOutline)" else ""))
      case many => Left(s"${many.size} headings match '${query}'; pass the exact title:\n" + many.take(8).map(s => s"  ${s.path}:${s.from}  ${s.title}").mkString("\n") + (if many.size > 8 then s"\n  +${many.size - 8} more" else ""))

  /** one section body (lines from the heading down to its first nested heading); nested sections as titles in the note unless nested = true */
  def section(path: String, lines: Vector[String], query: String, show: Int, nested: Boolean, width: Int = 400): Qr[MdLine] =
    val secs = sections(path, lines)
    pick(secs, query) match
      case Left(msg) => new Qr(Vector.empty[MdLine], "", msg, show)
      case Right(s) =>
        val bodyTo = if nested then s.to else s.firstChild - 1
        val raw = (s.bodyFrom to bodyTo).filter(_ >= 1).filter(_ <= lines.size).map(i => MdLine(path, i, cut(lines(i - 1), width))).toVector
        val body = raw.dropWhile(_.text.trim.isEmpty).reverse.dropWhile(_.text.trim.isEmpty).reverse
        val subs = secs.filter(x => x.from > s.from && x.from <= s.to && x.level > s.level)
        val subNote =
          if nested || subs.isEmpty then ""
          else "nested: " + subs.take(12).map(x => s"${"#" * x.level} ${x.title} (L${x.from}-${x.to}, ${size(x.chars)})").mkString("; ") + (if subs.size > 12 then s"; +${subs.size - 12} more" else "")
        val title = s"${path}:${s.from}-${s.to}  ${"#" * s.level} ${s.title}  (${s.to - s.from + 1} lines, ${size(s.chars)})"
        new Qr(body, title, subNote, show, n => s"mdSection(\"${path}\", \"${s.title.replace("\"", "'")}\", show = ${n}" + (if nested then ", nested = true)" else ")"))

  final case class MdEntry(path: String, line: Int, title: String, first: Vector[String]) extends Row:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "title" -> jstr(title), "first" -> Json.arr(first.map(jstr)*))
    override def toString: String = s"${path}:${line}  ${title}" + first.map("\n    " + _).mkString

  /** the last n sections of an append-only log (entry level = the commonest heading level below H1 unless given), file order, last = newest */
  def recent(path: String, lines: Vector[String], n: Int, firstLines: Int, level: Int): Qr[MdEntry] =
    val secs = sections(path, lines)
    val below = secs.filter(_.level >= 2)
    val pool = if below.nonEmpty then below else secs
    val lvl = if level > 0 then level else pool.groupBy(_.level).toVector.sortBy((l, xs) => (-xs.size, l)).headOption.map(_._1).getOrElse(1)
    val entries = secs.filter(_.level == lvl)
    val last = entries.takeRight(n)
    val rows = last.map { s =>
      val body = (s.bodyFrom to s.to).filter(_ <= lines.size).map(i => lines(i - 1)).map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#"))
      MdEntry(path, s.from, s.title, body.take(firstLines).map(cut(_, 140)).toVector)
    }
    new Qr(rows, s"${path}: last ${rows.size} of ${entries.size} '${"#" * lvl}' sections (file order, the last is the newest)", if rows.isEmpty then "(no sections)" else "", math.max(n, 1))

  final case class MdHit(path: String, line: Int, section: String, text: String, snippet: Boolean) extends Row:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "section" -> jstr(section), "text" -> jstr(cut(text.trim, 120)))
    override def toString: String = s"${path}:${line} in \"${section}\"" + (if snippet then "  " + cut(text.trim, 80) else "")

  private def sectionAt(headings: Vector[MarkdownNavigation.Heading], line: Int): String =
    headings.takeWhile(_.line <= line).lastOption.fold("(top)")(_.title)

  /** matches of a regex in Markdown files: path:line in "Section title", one line each */
  def find(docs: Vector[(String, Vector[String])], regex: String, show: Int, snippet: Boolean, call: Int => String): Qr[MdHit] =
    Try(("(?i)" + regex).r) match
      case Failure(e) => new Qr(Vector.empty[MdHit], "", s"bad regex '${regex}': ${e.getMessage.linesIterator.next()}", show)
      case Success(rx) =>
        val hits = docs.flatMap { (path, lines) =>
          lazy val hs = MarkdownNavigation.headings(path, lines)
          lines.zipWithIndex.collect { case (l, i) if rx.findFirstIn(l).isDefined => MdHit(path, i + 1, sectionAt(hs, i + 1), l, snippet) }
        }
        new Qr(hits, s"${hits.size} matches in ${hits.map(_.path).distinct.size} of ${docs.size} files for /${regex}/", if hits.isEmpty then "(none)" else "", show, call)

  final case class MdBack(path: String, line: Int, section: String, label: String) extends Row:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "section" -> jstr(section), "label" -> jstr(cut(label, 60)))
    override def toString: String = s"${path}:${line} in \"${section}\"" + (if label.isEmpty then "" else s"  [${cut(label, 50)}]")

  /** Markdown links (inline and reference) whose local target resolves to the given file */
  def linksTo(docs: Vector[(String, Vector[String])], target: String, resolve: (String, String) => Option[String], show: Int, call: Int => String): Qr[MdBack] =
    val want = target.trim.stripPrefix("./")
    val hits = docs.flatMap { (path, lines) =>
      lazy val hs = MarkdownNavigation.headings(path, lines)
      MarkdownNavigation.links(path, lines).flatMap { l =>
        resolve(path, l.target).filter(r => r == want || (!want.contains("/") && r.endsWith("/" + want))).map(_ => MdBack(path, l.line, sectionAt(hs, l.line), l.label))
      }
    }
    new Qr(hits, s"${hits.size} links to ${want} from ${hits.map(_.path).distinct.size} files", if hits.isEmpty then "(none)" else "", show, call)

/** Build and test output: Mill/munit/scalatest text to typed rows. */
object Mb:
  private val esc = 27.toChar.toString
  private val AnsiRe = (esc + """\[[0-9;]*[A-Za-z]""").r
  private val PrefixRe = """^\[?(\d+)(?:-(\d+))?\] ?(.*)$""".r
  final case class L(id: String, text: String)

  /** Mill prefixes each line with its task id ("1089-07] "); ANSI colours are dropped. Lines of one task keep their id, so parallel suites can be told apart. */
  def lines(raw: String): Vector[L] =
    raw.linesIterator.map(AnsiRe.replaceAllIn(_, "")).map {
      case PrefixRe(a, b, rest) => L(if b == null then a else s"${a}-${b}", rest)
      case other => L("", other)
    }.toVector

  sealed trait BuildRow extends Row
  /** the status line of one build or test call; counts as JSON fields */
  final case class Summary(kind: String, module: String, status: String, text: String, counts: Vector[(String, Int)], seconds: Int) extends BuildRow:
    def row: Json = jobj("kind" -> jstr(kind), "module" -> jstr(module), "status" -> jstr(status), "counts" -> Json.obj(counts.map((k, v) => k -> jint(v))*), "seconds" -> jint(seconds), "text" -> jstr(text))
    override def toString: String = text
  final case class Tail(text: String) extends BuildRow:
    def row: Json = jobj("text" -> jstr(text))
    override def toString: String = text
  final case class CompileError(path: String, line: Int, msg: String) extends BuildRow:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "msg" -> jstr(msg))
    override def toString: String = s"${path}:${line}: ${msg}"
  final case class TestFailure(suite: String, test: String, path: String, line: Int, msg: String) extends BuildRow:
    def at: String = if path.isEmpty then "?" else if line > 0 then s"${path}:${line}" else path
    def row: Json = jobj("at" -> jstr(at), "suite" -> jstr(suite), "test" -> jstr(test), "msg" -> jstr(msg))
    override def toString: String = s"${at}  ${suite.split('.').last}.${test}: ${msg}"

  private val ErrH1 = """^\[error\]\s+(\S+\.(?:scala|java)):(\d+):(\d+)\s*$""".r
  private val ErrH2 = """^\[error\]\s+-- .*?(\S+\.(?:scala|java)):(\d+):(\d+)\s*-*\s*$""".r
  private val ErrH3 = """^\[error\]\s+(\S+\.(?:scala|java)):(\d+)(?::(\d+))?:\s+(.+)$""".r
  private val WarnH = """^\[warn\]\s+(?:-- .*?)?(\S+\.(?:scala|java)):(\d+)(?::(\d+))?.*$""".r
  private val Caret = """^[\s|]*\^+[\s|]*$""".r

  def relPath(root: String, p: String): String =
    val prefix = root.stripSuffix("/") + "/"
    if root.nonEmpty && p.startsWith(prefix) then p.drop(prefix.length) else p

  /** compile errors: Scala 3 ("[error] path:l:c", code, carets, message), "[error] -- [E007] ...: path:l:c ---" and scalac/javac one-liners; deduplicated */
  def compileErrors(ls: Vector[L], root: String = ""): Vector[CompileError] =
    def header(t: String): Boolean = t.startsWith("[error] --") || ErrH1.matches(t) || ErrH2.matches(t) || ErrH3.matches(t)
    def bodyAfter(i: Int): Vector[String] =
      ls.drop(i + 1).takeWhile(x => x.id == ls(i).id && !header(x.text) && !x.text.startsWith("[warn]") && !x.text.startsWith("[info]") && x.text.stripPrefix("[error]").trim.nonEmpty)
        .map(_.text.stripPrefix("[error] ")).filterNot(t => """(?i)^\w+ errors? found$""".r.matches(t.trim)).toVector
    def message(body: Vector[String]): String =
      val afterCaret = body.dropWhile(b => Caret.findFirstIn(b).isEmpty).drop(1)
      val src = if afterCaret.nonEmpty then afterCaret else body
      val cleaned = src.map(_.replaceAll("""^\s*\|\s?""", "").trim).filter(_.nonEmpty)
      if cleaned.isEmpty then "(no message)" else MdNav.cut(cleaned.take(2).mkString(" "), 200)
    val found = ls.zipWithIndex.flatMap { (l, i) =>
      l.text match
        case ErrH1(p, ln, _) => Some(CompileError(relPath(root, p), ln.toInt, message(bodyAfter(i))))
        case ErrH2(p, ln, _) => Some(CompileError(relPath(root, p), ln.toInt, message(bodyAfter(i))))
        case ErrH3(p, ln, _, m) => Some(CompileError(relPath(root, p), ln.toInt, MdNav.cut(m, 200)))
        case _ => None
    }
    found.distinct

  def warningCount(ls: Vector[L]): Int =
    ls.flatMap(l => l.text match { case WarnH(p, ln, _) => Some((p, ln)); case _ => None }).distinct.size

  final case class SuiteRun(name: String, failed: Int, ignored: Int, total: Int)
  private val FinishedRe = """^Test run (\S+) finished: (\d+) failed, (\d+) ignored, (\d+) total.*$""".r
  private val RunningRe = """^Running Test Class (\S+)\s*$""".r
  private val MunitFail = """^==> X (.+)$""".r
  private val TimeTail = """^(.*?) (\d+(?:\.\d+)?)m?s(?: (.*))?$""".r
  private val LocTail = """^.*?(\S+\.scala):(\d+)\s*$""".r
  private val FrameRe = """^\s*at (\S+)\((\S+\.scala):(\d+)\)\s*$""".r
  private val ContextRe = """^\d+:.*$""".r
  private val ScalaTestFail = """^\s*-? ?(.+?) \*\*\* FAILED \*\*\*.*$""".r
  private val ScalaTestLoc = """^\s+(.*?)\s*\((\S+\.scala):(\d+)\)\s*$""".r
  private val SuiteHead = """^([\w.$]+):\s*$""".r

  def suiteRuns(ls: Vector[L]): Vector[SuiteRun] =
    ls.flatMap(l => l.text match
      case FinishedRe(n, f, i, t) => Some(SuiteRun(n, f.toInt, i.toInt, t.toInt))
      case _ => None
    ).groupBy(_.name).values.map(_.last).toVector.sortBy(_.name)

  private def blockEnd(t: String): Boolean =
    t.startsWith("Test run ") || t.startsWith("Running Test Class") || t.startsWith("==> ") || """^\S+: finished\b.*""".r.matches(t)

  /** failed tests: munit blocks ("==> X Suite.test 0.05s Exception: path:line", context, message) grouped by Mill task id, and scalatest "*** FAILED ***" lines */
  def testFailures(ls: Vector[L], root: String = "", fileOf: String => Option[String] = _ => None): Vector[TestFailure] =
    val suites = (suiteRuns(ls).map(_.name) ++ ls.flatMap(l => l.text match { case RunningRe(n) => Some(n); case _ => None })).distinct
    def splitName(rest: String): (String, String) =
      suites.filter(s => rest.startsWith(s + ".")).sortBy(-_.length).headOption match
        case Some(s) => (s, rest.drop(s.length + 1))
        case None => val i = rest.indexOf(' '); val head = if i < 0 then rest else rest.take(i); val d = head.lastIndexOf('.'); if d < 0 then ("", rest) else (rest.take(d), rest.drop(d + 1))
    val munit = ls.zipWithIndex.flatMap { (l, i) =>
      l.text match
        case MunitFail(rest0) =>
          val rest = rest0
          val (nameAndTime, tail) = rest match
            case TimeTail(n, _, t) => (n, Option(t).getOrElse(""))
            case other => (other, "")
          val (suite, test) = splitName(nameAndTime)
          val block = ls.drop(i + 1).takeWhile(x => x.id != l.id || !blockEnd(x.text)).filter(_.id == l.id).map(_.text)
          val lastCtx = block.lastIndexWhere(b => ContextRe.matches(b))
          val cands = (if lastCtx >= 0 then block.drop(lastCtx + 1) else block).map(_.trim).filter(b => b.nonEmpty && !b.startsWith("at ") && !b.startsWith("=>"))
          val msg = MdNav.cut(cands.headOption.getOrElse(tail.trim), 160)
          val (p, ln) = tail match
            case LocTail(p0, l0) => (relPath(root, p0), l0.toInt)
            case _ =>
              block.collectFirst { case FrameRe(c, f, n) if !(c.startsWith("munit.") || c.startsWith("scala.") || c.startsWith("java.") || c.startsWith("org.scalatest")) => (f, n.toInt) }
                .fold(("", 0))((f, n) => (fileOf(f).getOrElse(f), n))
          Some(TestFailure(suite, test, p, ln, if msg.isEmpty then "(no message)" else msg))
        case _ => None
    }
    val scalatest = ls.zipWithIndex.flatMap { (l, i) =>
      l.text match
        case ScalaTestFail(name) =>
          val suite = ls.take(i).reverse.takeWhile(_.id == l.id).collectFirst { case L(_, SuiteHead(s)) => s }.getOrElse("")
          val loc = ls.drop(i + 1).headOption.filter(_.id == l.id).flatMap(x => x.text match { case ScalaTestLoc(m, f, n) => Some((m, f, n.toInt)); case _ => None })
          Some(TestFailure(suite, name.trim, loc.fold("")(x => fileOf(x._2).getOrElse(x._2)), loc.fold(0)(_._3), loc.fold("(no message)")(x => MdNav.cut(x._1, 160))))
        case _ => None
    }
    (munit ++ scalatest).distinct

  /** module as typed by a person (ui.common, ui/common, ui.common.test) to a Mill task prefix */
  def millModule(module: String): String = module.trim.replace('/', '.').stripPrefix(".").stripSuffix(".")
  def compileTarget(module: String): String = millModule(module).stripSuffix(".compile") + ".compile"
  def testBase(module: String): String =
    val m = millModule(module).stripSuffix(".testForked").stripSuffix(".test")
    m + ".test"

  /** the lines worth showing when nothing parsed: [error] lines if any, else the last non-noise lines */
  def tailRows(ls: Vector[L]): Vector[BuildRow] =
    val texts = ls.map(_.text).filter(t => t.trim.nonEmpty && !t.startsWith("WARNING"))
    val errs = texts.filter(_.contains("[error]"))
    (if errs.nonEmpty then errs.takeRight(5) else texts.takeRight(5)).map(t => Tail(MdNav.cut(t, 160)))

  def compileReport(module: String, exit: Int, text: String, seconds: Int, show: Int, root: String, logPath: String, call: Int => String): Qr[BuildRow] =
    val ls = lines(text)
    val errs = compileErrors(ls, root)
    val warns = warningCount(ls)
    val target = millModule(module)
    val rows: Vector[BuildRow] =
      if exit == 0 then Vector(Summary("compile", target, "ok", s"${target} compile: ok (${warns} warnings, ${seconds}s)", Vector("errors" -> 0, "warnings" -> warns), seconds))
      else if errs.nonEmpty then Summary("compile", target, "failed", s"${target} compile: FAILED, ${errs.size} errors (${warns} warnings, ${seconds}s)", Vector("errors" -> errs.size, "warnings" -> warns), seconds) +: errs
      else Summary("compile", target, "failed", s"${target} compile: FAILED (exit ${exit}), no error location parsed; last lines (full log ${logPath}):", Vector("errors" -> 0), seconds) +:
        tailRows(ls)
    new Qr(rows, "", "", show + 1, call)

  def testReport(module: String, exit: Int, text: String, seconds: Int, show: Int, root: String, logPath: String, fileOf: String => Option[String], call: Int => String): Qr[BuildRow] =
    val ls = lines(text)
    val target = millModule(module)
    val runs = suiteRuns(ls)
    val fails = testFailures(ls, root, fileOf)
    val total = runs.map(_.total).sum
    val failed = runs.map(_.failed).sum
    val ignored = runs.map(_.ignored).sum
    val passed = math.max(0, total - failed - ignored)
    val errs = compileErrors(ls, root)
    val rows: Vector[BuildRow] =
      if runs.isEmpty && errs.nonEmpty then Summary("test", target, "compile-failed", s"${target}: did not run, compile FAILED, ${errs.size} errors (${seconds}s)", Vector("errors" -> errs.size), seconds) +: errs
      else if runs.isEmpty then
        Summary("test", target, if exit == 0 then "no-tests" else "failed", s"${target}: no test results parsed (exit ${exit}, ${seconds}s); last lines (full log ${logPath}):", Vector("total" -> 0), seconds) +:
          tailRows(ls)
      else
        val status = if failed > 0 || exit != 0 then "failed" else "passed"
        val counts = Vector("passed" -> passed, "failed" -> failed, "ignored" -> ignored, "total" -> total, "suites" -> runs.size)
        val unlisted = if failed > fails.size then Vector(Tail(s"${failed - fails.size} failed test(s) without a parsed block; full log ${logPath}")) else Vector.empty
        Summary("test", target, status, s"${target}: ${passed} passed, ${failed} failed, ${ignored} ignored (${total} total, ${runs.size} suites, ${seconds}s)", counts, seconds) +: (fails ++ unlisted)
    new Qr(rows, "", "", show + 1, call)

  /** test suites of a module found by scanning its test sources (no run): literal test("...") calls per suite; law/property suites generate tests at run time */
  final case class SuiteRow(path: String, line: Int, name: String, tests: Vector[String], generated: Boolean, names: Boolean) extends Row:
    def row: Json = jobj("at" -> jstr(s"${path}:${line}"), "suite" -> jstr(name), "tests" -> jint(tests.size), "generated" -> Json.fromBoolean(generated), "names" -> Json.arr(tests.map(jstr)*))
    override def toString: String =
      val head = s"${path}:${line}  ${name}  ${tests.size} tests" + (if generated then " (+ generated: checkAll/forAll)" else "")
      if names then head + tests.map("\n    - " + _).mkString else head

  private val SuiteDecl = """^\s*(?:final |abstract |private |sealed )*(?:class|object)\s+(\w+)\b.*\bextends\b.*(?:Suite|Spec|Test|Tests|Properties|Laws)\b.*$""".r
  private val TestCall = """\b(?:test|it|property)\(\s*"((?:[^"\\]|\\.)*)"""".r
  private val Generated = """\b(?:checkAll|forAll|forAllNoShrink|property)\b""".r

  def testsOf(docs: Vector[(String, Vector[String])], module: String, names: Boolean, show: Int): Qr[SuiteRow] =
    val dir = millModule(module).stripSuffix(".test").replace('.', '/')
    val inTests = docs.filter((p, _) => p.endsWith(".scala") && (dir.isEmpty || p.startsWith(dir + "/")) && QueryPaths.isTestPath(p) && (dir.isEmpty || QueryPaths.moduleOf(p) == dir))
    val rows = inTests.sortBy(_._1).flatMap { (path, lines) =>
      val decls = lines.zipWithIndex.collect { case (SuiteDecl(n), i) if !lines(i).contains("abstract ") => (n, i + 1) }
      decls.zipWithIndex.map { case ((n, from), k) =>
        val to = decls.lift(k + 1).map(_._2 - 1).getOrElse(lines.size)
        val body = lines.slice(from - 1, to)
        val tests = body.flatMap(l => TestCall.findAllMatchIn(l).map(_.group(1)))
        SuiteRow(path, from, n, tests, tests.isEmpty && body.exists(l => Generated.findFirstIn(l).isDefined), names)
      }
    }
    val title = s"${millModule(module)} test sources: ${rows.size} suites, ${rows.map(_.tests.size).sum} literal test(...) calls (static scan; test(...) gives the run totals)"
    new Qr(rows, title, if rows.isEmpty then "(no suites found under " + dir + "/ test dirs)" else "", show, n => s"testsOf(\"${millModule(module)}\", names = ${names}, show = ${n})")

/** The process boundary: mill --no-daemon, one job at a time, never blocking a call longer than waitSec (the job keeps running; call again for the result). */
final case class RunOut(exit: Int, text: String, seconds: Int)

final class BuildRunner(root: os.Path, millCmd: Vector[String] = Vector("mill", "--no-daemon"), timeoutSec: Int = 1500, invocationLog: Option[os.Path] = None):
  private final class Job(val key: String, val started: Long, val done: Future[RunOut]):
    @volatile var proc: Option[os.SubProcess] = None
  private val jobs = java.util.concurrent.ConcurrentHashMap[String, Job]()
  private given ExecutionContext = ExecutionContext.global

  private def start(key: String, cmd: Vector[String]): Job =
    val promise = scala.concurrent.Promise[RunOut]()
    val job = new Job(key, System.nanoTime(), promise.future)
    invocationLog.foreach(f => Try(os.write.append(f, s"${System.currentTimeMillis()}\t${cmd.mkString(" ")}\n", createFolders = true)))
    Future {
      val t0 = System.nanoTime()
      def secs = ((System.nanoTime() - t0) / 1000000000L).toInt
      val result = Try {
        val p = os.proc(cmd).spawn(cwd = root, mergeErrIntoOut = true)
        job.proc = Some(p)
        Future { if !p.waitFor(timeoutSec * 1000L) then p.destroyForcibly() }
        val reader = java.io.BufferedReader(java.io.InputStreamReader(p.stdout.wrapped, java.nio.charset.StandardCharsets.UTF_8))
        val out = new StringBuilder
        Iterator.continually(reader.readLine()).takeWhile(_ != null).foreach(l => out.append(l).append('\n'))
        p.waitFor()
        RunOut(p.exitCode(), out.toString, secs)
      }
      promise.complete(Success(result.getOrElse(RunOut(-1, s"could not run ${cmd.mkString(" ")}: ${result.failed.toOption.fold("")(_.toString)}", secs))))
    }
    job

  /** Right(output) when the job for this key finished within waitSec; Left(text) while it still runs or when another job holds the single mill slot. */
  def run(key: String, args: Vector[String], waitSec: Int): Either[String, RunOut] =
    jobs.entrySet().removeIf(e => e.getKey != key && e.getValue.done.isCompleted)
    val other = jobs.keySet().toArray.map(_.toString).find(_ != key)
    if other.isDefined then Left(s"busy: ${other.get} is still running (one mill at a time); call it again to collect it, or cancelBuilds()")
    else
      val job = jobs.computeIfAbsent(key, k => start(k, millCmd ++ args))
      Try(Await.result(job.done, math.max(1, math.min(waitSec, 55)).seconds)) match
        case Success(out) => jobs.remove(key); Right(out)
        case Failure(_: java.util.concurrent.TimeoutException) =>
          Left(s"${key} is still running after ${(System.nanoTime() - job.started) / 1000000000L}s; the build continues, call the same function again to wait for it")
        case Failure(e) => jobs.remove(key); Right(RunOut(-1, e.toString, 0))

  def cancel(): String =
    val ps = jobs.values().toArray.toVector.collect { case j: Job => j }
    ps.foreach(_.proc.foreach(_.destroyForcibly()))
    jobs.clear()
    s"cancelled ${ps.size} build(s)"

/** compile / test as REPL functions over a BuildRunner */
final class Builds(runner: BuildRunner, root: String, fileOf: String => Option[String], logDir: os.Path):
  private def save(name: String, text: String): String =
    Try { os.makeDir.all(logDir); val p = logDir / name; os.write.over(p, text.linesIterator.map(l => Mb.lines(l).head.text).mkString("\n")); p.relativeTo(os.Path(root)).toString }.getOrElse("")

  private def running(kind: String, module: String, msg: String, call: String): Qr[Mb.BuildRow] =
    new Qr(Vector[Mb.BuildRow](Mb.Summary(kind, module, "running", (if kind == "compile" then s"${module} compile: ${msg}" else s"${module}: ${msg}") + s" [${call}]", Vector.empty, 0)), "", "", 1)

  def cancel(): String = runner.cancel()

  def compile(module: String, show: Int, waitSec: Int): Qr[Mb.BuildRow] =
    val target = Mb.compileTarget(module)
    val call = s"compile(\"${Mb.millModule(module)}\")"
    runner.run(s"compile ${target}", Vector(target), waitSec) match
      case Left(msg) => running("compile", Mb.millModule(module), msg, call)
      case Right(out) => Mb.compileReport(module, out.exit, out.text, out.seconds, show, root, save("build-last.log", out.text), n => s"compile(\"${Mb.millModule(module)}\", show = ${n})")

  def test(module: String, only: String, show: Int, waitSec: Int): Qr[Mb.BuildRow] =
    val base = Mb.testBase(module)
    val args = if only.trim.isEmpty then Vector(base) else Vector(base + ".testOnly", only.trim)
    val call = s"test(\"${Mb.millModule(module)}\"" + (if only.isEmpty then ")" else s", only = \"${only}\")")
    runner.run(s"test ${args.mkString(" ")}", args, waitSec) match
      case Left(msg) => running("test", base, msg, call)
      case Right(out) => Mb.testReport(base, out.exit, out.text, out.seconds, show, root, save("build-last.log", out.text), fileOf, n => s"test(\"${Mb.millModule(module)}\", only = \"${only}\", show = ${n})")
