import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import scala.util.control.NonFatal
import io.circe.Json

/** Notes: short facts with "path:line" references, kept in notes.jsonl next to the helpers. Each reference carries the
  * sha-256 of the file as it was when the note was written; a note whose file changed or vanished is stale.
  * Shared by the REPL (note, notes) and the tests; JDK and circe only.
  */
object Notes:
  final case class Ref(path: String, loc: String, sha: String)
  final case class Note(id: String, ts: String, text: String, refs: Vector[Ref])
  enum Status:
    case Valid
    case Stale(why: Vector[String])

  private val RefSyntax = """^(.*?):(\d+(?:-\d+)?)$""".r

  def sha256(path: Path): String =
    java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))

  private def shortId(text: String, refs: Vector[Ref]): String =
    val digest = MessageDigest.getInstance("SHA-256").digest((text + "\n" + refs.map(r => r.path + ":" + r.loc).mkString("\n")).getBytes(StandardCharsets.UTF_8))
    java.util.HexFormat.of().formatHex(digest, 0, 3)

  /** "path:12", "path:12-30" or "path"; absolute paths under root are made relative; anything outside root or missing is an error. */
  def parseRef(root: Path, raw: String): Either[String, Ref] =
    val (spec, loc) = raw.trim match
      case RefSyntax(p, l) => (p, l)
      case other => (other, "")
    val resolved = root.resolve(spec).normalize
    if !resolved.startsWith(root.normalize) then Left(s"ref outside the project root: $raw")
    else if !Files.isRegularFile(resolved) then Left(s"ref is not a file: $raw")
    else Right(Ref(root.normalize.relativize(resolved).toString, loc, sha256(resolved)))

  private def encode(note: Note): String =
    Json.obj(
      "id" -> Json.fromString(note.id),
      "ts" -> Json.fromString(note.ts),
      "text" -> Json.fromString(note.text),
      "refs" -> Json.arr(note.refs.map(r => Json.obj(
        "path" -> Json.fromString(r.path), "loc" -> Json.fromString(r.loc), "sha" -> Json.fromString(r.sha)))*)
    ).noSpaces

  private def decode(line: String): Option[Note] =
    io.circe.parser.parse(line).toOption.flatMap { json =>
      val c = json.hcursor
      for
        id <- c.get[String]("id").toOption
        ts <- c.get[String]("ts").toOption
        text <- c.get[String]("text").toOption
        refs <- c.downField("refs").as[Vector[Json]].toOption
      yield Note(id, ts, text, refs.flatMap { r =>
        val rc = r.hcursor
        for
          p <- rc.get[String]("path").toOption
          l <- rc.get[String]("loc").toOption
          s <- rc.get[String]("sha").toOption
        yield Ref(p, l, s)
      })
    }

  /** Lines of the file as notes; a line that does not parse is kept as raw text, never dropped. */
  private def load(file: Path): Vector[Either[String, Note]] =
    try
      if Files.exists(file) then
        Files.readAllLines(file, StandardCharsets.UTF_8).toArray.toVector.map(_.toString).filter(_.trim.nonEmpty)
          .map(l => decode(l).toRight(l))
      else Vector.empty
    catch case NonFatal(_) => Vector.empty

  private def store(file: Path, entries: Vector[Either[String, Note]]): Unit =
    Knowledge.writeAtomic(file, entries.map(_.fold(identity, encode)).map(_ + "\n").mkString)

  def status(root: Path, note: Note): Status =
    val why = note.refs.flatMap { r =>
      val file = root.resolve(r.path)
      if !Files.isRegularFile(file) then Some(s"${r.path} missing")
      else if sha256(file) != r.sha then Some(s"${r.path} changed")
      else None
    }
    if why.isEmpty then Status.Valid else Status.Stale(why)

  /** note(text, refs*): returns the confirmation or the reason nothing was written. */
  def add(root: Path, file: Path, text: String, refs: Seq[String]): String =
    if text.trim.isEmpty then "not noted: empty text"
    else
      val parsed = refs.toVector.map(parseRef(root, _))
      parsed.collectFirst { case Left(error) => error } match
        case Some(error) => s"not noted: $error"
        case None =>
          try
            val resolved = parsed.collect { case Right(r) => r }
            val note = Note(shortId(text.trim, resolved), java.time.Instant.now.toString, text.trim, resolved)
            val kept = load(file).filterNot(_.exists(_.id == note.id))
            store(file, kept :+ Right(note))
            s"noted [${note.id}] (${resolved.size} refs)"
          catch case NonFatal(e) => s"not noted: ${e.getMessage}"

  private def describeRef(r: Ref): String = r.path + (if r.loc.isEmpty then "" else ":" + r.loc)

  /** notes(filter, prune): valid notes first, then stale ones marked with what changed. filter is a case-insensitive
    * regex over text and refs; prune deletes every stale note (whatever the filter) and says how many.
    */
  def list(root: Path, file: Path, filter: String, prune: Boolean): String =
    val entries = load(file)
    val all = entries.collect { case Right(n) => n }
    val unreadable = entries.collect { case Left(raw) => raw }
    val rx = scala.util.Try(("(?i)" + filter).r).toOption
    def matches(n: Note) = filter.isEmpty || rx.exists(r => r.findFirstIn(n.text + " " + n.refs.map(describeRef).mkString(" ")).isDefined)
    val judged = all.map(n => n -> status(root, n))
    val stale = judged.collect { case (n, Status.Stale(_)) => n }
    val pruned =
      if prune && stale.nonEmpty then
        try
          store(file, (judged.collect { case (n, Status.Valid) => Right(n) } ++ unreadable.map(Left(_))))
          stale.size
        catch case NonFatal(_) => 0
      else 0
    val shown = judged.filter((n, _) => matches(n)).filter((_, s) => pruned == 0 || s == Status.Valid)
    val valid = shown.collect { case (n, Status.Valid) => n }
    val staleShown = shown.collect { case (n, Status.Stale(why)) => (n, why) }
    val header =
      if all.isEmpty then "no notes"
      else s"notes: ${valid.size} valid" + (if pruned > 0 then s", pruned ${pruned} stale" else s", ${staleShown.size} stale") +
        (if unreadable.nonEmpty then s", ${unreadable.size} unreadable line(s) kept" else "")
    val body =
      valid.map(n => s"[${n.id}] ${n.text}" + (if n.refs.isEmpty then "" else "  -- " + n.refs.map(describeRef).mkString(", "))) ++
        staleShown.map((n, why) => s"STALE [${n.id}] ${n.text}  -- " + n.refs.map(describeRef).mkString(", ") + "  (" + why.mkString("; ") + ")")
    (header +: body).mkString("\n")
