import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import scala.util.control.NonFatal

/** Saved helpers: named definitions that compiled in a session, kept in a file the bridge loads after repl-init.
  * Pure text and file logic on the JDK only, shared by the bridge (records and loads), the REPL (saveHelper, helpers,
  * dropHelper) and the tests. A helper file is also a valid Scala source: each entry is a comment header
  * (tab separated: name, signature, purpose) followed by the definition source.
  */
object Knowledge:
  final case class Helper(name: String, signature: String, purpose: String, source: String)

  /** What the bridge did with the saved helpers at the last REPL start. */
  final case class LoadReport(loaded: Vector[String], skipped: Vector[(String, String)])

  private val Header = "//@helper\t"
  private val Modifier = "(?:(?:private|protected|final|implicit|inline|override|abstract|sealed|case|lazy|opaque|transparent|infix|open)\\s+)*"
  private val Plain = ("^" + Modifier + "(?:def|val|object|class|trait|enum|type)\\s+([A-Za-z_][A-Za-z0-9_]*|`[^`]+`)").r
  private val NamedGiven = ("^" + Modifier + "given\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*\\])?(?:\\([^)]*\\))*\\s*:").r
  private val Continuation = List("}", ")", "]", "end ")
  private val Leading = List("@", "//", "/*", "*")

  private def nameOf(line: String): Option[String] =
    Plain.findFirstMatchIn(line).orElse(NamedGiven.findFirstMatchIn(line)).map(_.group(1))

  private final case class Chunk(name: Option[String], lines: Vector[String])

  /** Top-level named definitions (def, val, lazy val, object, class, trait, enum, type, named given) of one evaluation,
    * each with the evaluation's import lines in front, in order. A chunk runs from its column-0 head line to the next
    * column-0 line that is not a closing bracket or "end"; companions with one name join into one entry. Patterns,
    * vars, extensions, anonymous givens and plain statements are skipped.
    */
  def definitions(code: String): Vector[(String, String)] =
    val lines = code.replace("\r\n", "\n").linesIterator.toVector
    val imports = lines.filter(_.startsWith("import ")).map(_.trim).distinct
    val (done, _, open) = lines.foldLeft((Vector.empty[Chunk], Vector.empty[String], Option.empty[Chunk])) {
      case ((done, pending, open), line) =>
        def close = open.fold(done)(done :+ _)
        if line.trim.isEmpty then (done, pending, open.map(c => c.copy(lines = c.lines :+ line)))
        else if line.head.isWhitespace || Continuation.exists(line.startsWith) then
          (done, pending, open.map(c => c.copy(lines = c.lines :+ line)))
        else if Leading.exists(line.startsWith) then (close, pending :+ line, None)
        else nameOf(line) match
          case Some(n) => (close, Vector.empty, Some(Chunk(Some(n), pending :+ line)))
          case None => (close, Vector.empty, None)
    }
    val named = (done ++ open).collect { case Chunk(Some(n), ls) => n -> ls.mkString("\n").stripTrailing }
    named.map(_._1).distinct.map { n =>
      val body = named.filter(_._1 == n).map(_._2).mkString("\n")
      n -> (if imports.isEmpty then body else imports.mkString("\n") + "\n" + body)
    }

  /** The definition line up to its top-level " =", cut to 160 characters. */
  def signature(source: String): String =
    val head = source.linesIterator.map(_.trim)
      .find(l => l.nonEmpty && !l.startsWith("import ") && !Leading.exists(l.startsWith)).getOrElse("")
    val (_, cut) = head.indices.foldLeft((0, Option.empty[Int])) {
      case ((depth, Some(at)), _) => (depth, Some(at))
      case ((depth, None), i) =>
        head(i) match
          case '(' | '[' | '{' => (depth + 1, None)
          case ')' | ']' | '}' => (depth - 1, None)
          case '=' if depth == 0 && i > 0 && head(i - 1) == ' ' && !head.lift(i + 1).exists(c => c == '>' || c == '=') => (depth, Some(i))
          case _ => (depth, None)
    }
    val text = cut.fold(head)(head.take(_)).trim.stripSuffix(":").trim
    text.replace('\t', ' ').take(160)

  private def oneLine(text: String): String = text.replace('\t', ' ').linesIterator.map(_.trim).filter(_.nonEmpty).mkString(" ")

  def render(helpers: Vector[Helper]): String =
    helpers.map(h => s"$Header${h.name}\t${oneLine(h.signature)}\t${oneLine(h.purpose)}\n${h.source.stripTrailing}\n").mkString("\n")

  def parse(text: String): Vector[Helper] =
    val lines = text.replace("\r\n", "\n").linesIterator.toVector
    val starts = lines.indices.filter(i => lines(i).startsWith(Header)).toVector
    starts.zip(starts.drop(1) :+ lines.length).flatMap { (from, to) =>
      val body = lines.slice(from + 1, to).mkString("\n").trim
      lines(from).stripPrefix(Header).split("\t", 3).toVector match
        case Vector(name, sig, purpose) => Some(Helper(name, sig, purpose, body))
        case Vector(name, sig) => Some(Helper(name, sig, "", body))
        case _ => None
    }

  def upsert(helpers: Vector[Helper], helper: Helper): Vector[Helper] =
    if helpers.exists(_.name == helper.name) then helpers.map(h => if h.name == helper.name then helper else h)
    else helpers :+ helper

  def readHelpers(path: Path): Vector[Helper] =
    try if Files.exists(path) then parse(Files.readString(path, StandardCharsets.UTF_8)) else Vector.empty
    catch case NonFatal(_) => Vector.empty

  /** Write through a temporary sibling and an atomic move, so a reader never sees half a file. */
  def writeAtomic(path: Path, text: String): Unit =
    Files.createDirectories(path.getParent)
    val tmp = Files.createTempFile(path.getParent, path.getFileName.toString, ".tmp")
    Files.writeString(tmp, text, StandardCharsets.UTF_8)
    Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

  def writeHelpers(path: Path, helpers: Vector[Helper]): Unit = writeAtomic(path, render(helpers))

  def renderReport(report: LoadReport): String =
    (report.loaded.map(n => s"loaded\t$n") ++ report.skipped.map((n, e) => s"skipped\t$n\t${oneLine(e)}")).mkString("\n")

  def parseReport(text: String): LoadReport =
    val rows = text.linesIterator.map(_.split("\t", 3).toVector).toVector
    LoadReport(
      rows.collect { case Vector("loaded", n) => n },
      rows.collect { case Vector("skipped", n, e) => (n, e) })

  def readReport(path: Path): LoadReport =
    try if Files.exists(path) then parseReport(Files.readString(path, StandardCharsets.UTF_8)) else LoadReport(Vector.empty, Vector.empty)
    catch case NonFatal(_) => LoadReport(Vector.empty, Vector.empty)

  /** The first compile-error message line of a failed evaluation ("  |Not found: foo"), else its second line. */
  def errorLine(message: String): String =
    val body = message.linesIterator.map(_.stripTrailing).filter(_.nonEmpty).toVector
    val pipe = """^\s*\|\s*([^\s^].*)$""".r
    body.collectFirst { case pipe(text) => text }.orElse(body.drop(1).headOption).orElse(body.headOption).getOrElse("").trim.take(200)

  /** Session state locations: the bridge passes them to the REPL; without a bridge they fall back to <root>/.repl-session. */
  def stateDirectory(root: Path): Path = sys.env.get("SCALA_REPL_STATE_DIR").map(Path.of(_)).getOrElse(root.resolve(".repl-session"))
  def definitionsFile(root: Path): Path = sys.env.get("SCALA_REPL_DEFS_FILE").map(Path.of(_)).getOrElse(stateDirectory(root).resolve("bridge.defs.scala"))
  def reportFile(root: Path): Path = sys.env.get("SCALA_REPL_HELPER_REPORT").map(Path.of(_)).getOrElse(stateDirectory(root).resolve("bridge.helper-load.tsv"))

  /** saveHelper: copy the recorded source of name (see the bridge's definitions file) into helpers.scala.
    * Failure is a message, not an exception.
    */
  def save(directory: Path, definitions: Path, name: String, purpose: String): String =
    val recorded = readHelpers(definitions).find(_.name == name)
    if purpose.trim.isEmpty then "not saved: give a purpose (one line: the question family it answers)"
    else recorded match
      case None =>
        s"not saved: no evaluation of this session defined '$name' at top level (def, val, object, class, trait, named given); " +
          "define it in an evaluation that compiles, then save it"
      case Some(found) =>
        try
          val file = directory.resolve("helpers.scala")
          val saved = found.copy(signature = signature(found.source), purpose = oneLine(purpose))
          writeHelpers(file, upsert(readHelpers(file), saved))
          s"saved helper $name: ${saved.signature}"
        catch case NonFatal(e) => s"not saved: ${e.getMessage}"

  def drop(directory: Path, name: String): String =
    val file = directory.resolve("helpers.scala")
    val all = readHelpers(file)
    if !all.exists(_.name == name) then s"no saved helper '$name'"
    else
      try
        writeHelpers(file, all.filterNot(_.name == name))
        s"dropped helper $name (still defined in a running REPL until its next start)"
      catch case NonFatal(e) => s"not dropped: ${e.getMessage}"

  /** helpers(): one line per saved helper, with what happened to it at the last REPL start. */
  def list(directory: Path, reportFile: Path): String =
    val all = readHelpers(directory.resolve("helpers.scala"))
    val report = readReport(reportFile)
    if all.isEmpty then "no saved helpers"
    else all.map { h =>
      val state = report.skipped.collectFirst { case (n, e) if n == h.name => s"  [SKIPPED at start: $e]" }.getOrElse("")
      s"${h.signature}  // ${h.purpose}$state"
    }.mkString("\n")