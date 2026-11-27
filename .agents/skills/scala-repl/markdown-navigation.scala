import java.nio.charset.StandardCharsets
import java.nio.file.{FileAlreadyExistsException, Files, InvalidPathException, LinkOption, Path, Paths, StandardOpenOption}

object MarkdownNavigation:
  final case class Heading(path: String, line: Int, level: Int, title: String)
  final case class Link(path: String, line: Int, label: String, target: String)

  private[MarkdownNavigation] final case class ProjectFile(root: Path, target: Path, relative: String)

  final class Document private[MarkdownNavigation] (
      val path: String,
      val lines: Vector[String],
      private[MarkdownNavigation] val source: ProjectFile,
      private[MarkdownNavigation] val sourceText: String
  ):
    lazy val headings: Vector[Heading] = MarkdownNavigation.headings(path, lines)
    lazy val links: Vector[Link] = MarkdownNavigation.links(path, lines)

    def findHeader(title: String): Option[Section] =
      headings.find(_.title.equalsIgnoreCase(title.trim)).map(Section(this, _))

    def findHeaders(regex: String): Vector[Section] =
      val rx = regex.r
      headings.filter(h => rx.findFirstIn(h.title).isDefined).map(Section(this, _))

  final class SectionEdit private[MarkdownNavigation] (
      private val document: Document,
      private val updatedText: String
  ):
    def save(): Either[String, Document] =
      MarkdownNavigation.persist(document.source, document.sourceText, updatedText)

  final case class Section private[MarkdownNavigation] (document: Document, heading: Heading):
    private def endLine: Int =
      document.headings.find(h => h.line > heading.line && h.level <= heading.level)
        .map(_.line)
        .getOrElse(document.lines.size + 1)

    def text: String =
      document.lines
        .slice(heading.line - 1, endLine - 1)
        .reverse
        .dropWhile(_.trim.isEmpty)
        .reverse
        .mkString("\n")

    def getText: String = text

    def links: Vector[Link] =
      document.links.filter(link => link.line >= heading.line && link.line < endLine)

    def parent: Option[Section] =
      document.headings.takeWhile(_.line < heading.line).reverseIterator
        .find(_.level < heading.level)
        .map(Section(document, _))

    def descendants: Vector[Section] =
      document.headings.iterator
        .dropWhile(_.line <= heading.line)
        .takeWhile(_.line < endLine)
        .filter(_.level > heading.level)
        .map(Section(document, _))
        .toVector

    def replaceText(body: String): SectionEdit =
      new SectionEdit(document, MarkdownNavigation.replaceBody(document, heading, body))

  private val FencePattern = """^ {0,3}(`{3,}|~{3,}).*$""".r
  private val AtxHeadingPattern = """^ {0,3}(#{1,6})[ \t]+(.+?)\s*#*\s*$""".r
  private val SetextHeadingPattern = """^ {0,3}(=+|-+)\s*$""".r
  private val InlineLinkPattern = """!?\[([^\]]*)\]\(\s*(?:<([^>]+)>|([^\s)]+))(?:\s+["'][^)]*["'])?\s*\)""".r
  private val ReferenceDefinitionPattern = """^ {0,3}\[([^\]]+)\]:\s*(?:<([^>]+)>|(\S+))(?:\s+.*)?$""".r
  private val ReferenceUsePattern = """!?\[([^\]]+)\](?:\[([^\]]*)\])?""".r
  private val UriSchemePattern = """^[A-Za-z][A-Za-z0-9+.-]*:""".r

  private def resolveProjectFile(rootPath: String, path: String, mustExist: Boolean): Either[String, ProjectFile] =
    try
      val root = Paths.get(rootPath).toRealPath()
      val relativePath = Paths.get(path)
      if relativePath.isAbsolute then Left(s"Markdown path must be project-relative: $path")
      else if !path.endsWith(".md") then Left(s"Markdown path must end in .md: $path")
      else
        val candidate = root.resolve(relativePath).normalize()
        if !candidate.startsWith(root) then Left(s"Markdown path escapes the project root: $path")
        else if mustExist then
          if !Files.isRegularFile(candidate) then Left(s"Markdown file not found: $path")
          else
            val target = candidate.toRealPath()
            if target.startsWith(root) then Right(ProjectFile(root, target, root.relativize(target).toString.replace('\\', '/')))
            else Left(s"Markdown path resolves outside the project root: $path")
        else
          val parent = candidate.getParent
          if parent == null || !Files.isDirectory(parent) then
            Left(s"Markdown parent directory must already exist: $path")
          else
            val realParent = parent.toRealPath()
            if !realParent.startsWith(root) then Left(s"Markdown path resolves outside the project root: $path")
            else
              val target = realParent.resolve(candidate.getFileName)
              if Files.exists(target, LinkOption.NOFOLLOW_LINKS) then Left(s"Markdown file already exists: $path")
              else Right(ProjectFile(root, target, root.relativize(target).toString.replace('\\', '/')))
    catch
      case error: InvalidPathException => Left(s"Invalid Markdown path '$path': ${error.getMessage}")
      case error: java.io.IOException => Left(s"Could not resolve Markdown path '$path': ${error.getMessage}")

  private def document(file: ProjectFile, content: String): Document =
    new Document(file.relative, content.linesIterator.toVector, file, content)

  def loadDocument(rootPath: String, path: String): Either[String, Document] =
    resolveProjectFile(rootPath, path, mustExist = true).flatMap { file =>
      try Right(document(file, Files.readString(file.target, StandardCharsets.UTF_8)))
      catch case error: java.io.IOException => Left(s"Could not read Markdown file '$path': ${error.getMessage}")
    }

  def createDocument(rootPath: String, path: String, content: String): Either[String, Document] =
    resolveProjectFile(rootPath, path, mustExist = false).flatMap { file =>
      try
        Files.writeString(
          file.target,
          content,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE
        )
        val saved = Files.readString(file.target, StandardCharsets.UTF_8)
        if saved == content then Right(document(file, saved))
        else Left(s"Markdown write verification failed: $path")
      catch
        case _: FileAlreadyExistsException => Left(s"Markdown file already exists: $path")
        case error: java.io.IOException => Left(s"Could not create Markdown file '$path': ${error.getMessage}")
    }

  def replaceUnique(rootPath: String, path: String, anchor: String, replacement: String): Either[String, Document] =
    if anchor.isEmpty then Left("Markdown replacement anchor must not be empty")
    else
      resolveProjectFile(rootPath, path, mustExist = true).flatMap { file =>
        try
          val current = Files.readString(file.target, StandardCharsets.UTF_8)
          val first = current.indexOf(anchor)
          if first < 0 then Left(s"Markdown anchor not found in $path")
          else if current.indexOf(anchor, first + 1) >= 0 then Left(s"Markdown anchor is not unique in $path")
          else
            val updated = current.substring(0, first) + replacement + current.substring(first + anchor.length)
            persist(file, current, updated)
        catch
          case error: java.io.IOException => Left(s"Could not edit Markdown file '$path': ${error.getMessage}")
      }

  private def persist(file: ProjectFile, expected: String, updated: String): Either[String, Document] =
    try
      val current = Files.readString(file.target, StandardCharsets.UTF_8)
      if current != expected then Left(s"Markdown file changed since it was read: ${file.relative}")
      else
        Files.writeString(
          file.target,
          updated,
          StandardCharsets.UTF_8,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING
        )
        val saved = Files.readString(file.target, StandardCharsets.UTF_8)
        if saved == updated then Right(document(file, saved))
        else Left(s"Markdown write verification failed: ${file.relative}")
    catch
      case error: java.io.IOException => Left(s"Could not save Markdown file '${file.relative}': ${error.getMessage}")

  private def lineStartOffsets(text: String): Vector[Int] =
    val breaks = text.indices.collect {
      case i if text.charAt(i) == '\n' => i + 1
      case i if text.charAt(i) == '\r' && (i + 1 == text.length || text.charAt(i + 1) != '\n') => i + 1
    }.toVector
    0 +: breaks

  private def isLineBreak(char: Char): Boolean = char == '\r' || char == '\n'

  private def stripLineBreaks(text: String): String =
    text.dropWhile(isLineBreak).reverse.dropWhile(isLineBreak).reverse

  private def lineEnding(text: String): String =
    if text.contains("\r\n") then "\r\n"
    else if text.indexOf('\n') >= 0 then "\n"
    else if text.indexOf('\r') >= 0 then "\r"
    else "\n"

  private def replaceBody(document: Document, heading: Heading, body: String): String =
    val original = document.sourceText
    val newline = lineEnding(original)
    val isAtxHeading = document.lines.lift(heading.line - 1).exists(line => AtxHeadingPattern.findFirstMatchIn(line).isDefined)
    val headerLastLine =
      if !isAtxHeading && document.lines.lift(heading.line).exists(line => SetextHeadingPattern.findFirstMatchIn(line).isDefined)
      then heading.line + 1
      else heading.line
    val nextHeadingLine = document.headings.find(_.line > headerLastLine).map(_.line)
    val offsets = lineStartOffsets(original)
    val bodyStart = offsets.lift(headerLastLine).getOrElse(original.length)
    val bodyEnd = nextHeadingLine.flatMap(line => offsets.lift(line - 1)).getOrElse(original.length)
    val replacement = stripLineBreaks(body.replace("\r\n", "\n").replace('\r', '\n').replace("\n", newline))
    val prefix = original.substring(0, bodyStart)
    val separatedPrefix =
      if replacement.nonEmpty && !prefix.endsWith("\n") && !prefix.endsWith("\r") then prefix + newline
      else prefix
    val suffix = original.substring(bodyEnd)
    val separator =
      if nextHeadingLine.isDefined then if replacement.nonEmpty then newline + newline else newline
      else if replacement.nonEmpty && (original.endsWith("\n") || original.endsWith("\r")) then newline
      else ""
    separatedPrefix + replacement + separator + suffix

  def visibleLines(lines: Vector[String]): Vector[(Int, String)] =
    val frontMatterStart =
      lines.headOption.filter(_.trim == "---").flatMap { _ =>
        lines.zipWithIndex.drop(1)
          .find((line, _) => line.trim == "---" || line.trim == "...")
          .map(_._2 + 1)
      }.getOrElse(0)
    val body = lines.zipWithIndex.drop(frontMatterStart).map((line, index) => (index + 1, line))
    val (_, reversed) = body.foldLeft((Option.empty[(Char, Int)], List.empty[(Int, String)])) {
      case ((fence, visible), (lineNumber, line)) =>
        line match
          case FencePattern(marker) =>
            fence match
              case None => (Some((marker.head, marker.length)), visible)
              case Some((char, length)) if char == marker.head && marker.length >= length => (None, visible)
              case _ => (fence, visible)
          case _ if fence.nonEmpty => (fence, visible)
          case _ => (None, (lineNumber, line) :: visible)
    }
    reversed.reverse.toVector

  def plainText(text: String): String =
    text
      .replaceAll("""^ {0,3}#{1,6}\s+""", "")
      .replaceAll("""!\[([^\]]*)\]\([^)]*\)""", "$1")
      .replaceAll("""\[([^\]]+)\]\[[^\]]*\]""", "$1")
      .replaceAll("""\[([^\]]+)\]\([^)]*\)""", "$1")
      .replaceAll("""<[^>]+>""", "")
      .replaceAll("""[`*_~]""", "")
      .replaceAll("""\s+""", " ")
      .trim

  def headings(path: String, lines: Vector[String]): Vector[Heading] =
    val visible = visibleLines(lines)
    val atx = visible.flatMap { case (lineNumber, line) =>
      line match
        case AtxHeadingPattern(marks, title) =>
          Some(Heading(path, lineNumber, marks.length, plainText(title)))
        case _ => None
    }
    val setext = visible.sliding(2).flatMap {
      case Vector((lineNumber, title), (underlineLine, underline))
          if underlineLine == lineNumber + 1 && title.trim.nonEmpty =>
        SetextHeadingPattern.findFirstMatchIn(underline).map { matched =>
          val marker = matched.group(1)
          Heading(path, lineNumber, if marker.head == '=' then 1 else 2, plainText(title))
        }
      case _ => None
    }.toVector
    (atx ++ setext).sortBy(_.line)

  def links(path: String, lines: Vector[String]): Vector[Link] =
    val visible = visibleLines(lines)
    def referenceKey(s: String): String = s.trim.toLowerCase(java.util.Locale.ROOT).replaceAll("""\s+""", " ")
    val references = visible.flatMap { case (_, line) =>
      line match
        case ReferenceDefinitionPattern(label, angleTarget, plainTarget) =>
          Option(angleTarget).orElse(Option(plainTarget)).map(target => referenceKey(label) -> target)
        case _ => None
    }.toMap
    val inlineLinks = visible.flatMap { case (lineNumber, line) =>
      val text = line.replaceAll("""`+[^`]*`+""", "")
      InlineLinkPattern.findAllMatchIn(text).map { matched =>
        val target = Option(matched.group(2)).orElse(Option(matched.group(3))).getOrElse("")
        Link(path, lineNumber, plainText(matched.group(1)), target)
      }.toVector
    }
    val referenced = visible.flatMap { case (lineNumber, line) =>
      if ReferenceDefinitionPattern.findFirstMatchIn(line).isDefined then Vector.empty
      else
        val text = line.replaceAll("""`+[^`]*`+""", "")
        ReferenceUsePattern.findAllMatchIn(text).flatMap { matched =>
          val after = text.substring(matched.end).dropWhile(_.isWhitespace)
          val id = Option(matched.group(2)).filter(_.nonEmpty).getOrElse(matched.group(1))
          if after.startsWith("(") then None
          else references.get(referenceKey(id)).map(target => Link(path, lineNumber, plainText(matched.group(1)), target))
        }.toVector
    }
    (inlineLinks ++ referenced).distinct.sortBy(_.line)

  def resolveLocalLink(rootPath: String, sourcePath: String, target: String): Option[String] =
    val raw = target.trim.stripPrefix("<").stripSuffix(">")
    val pathPart = raw.takeWhile(_ != '#').takeWhile(_ != '?')
    if pathPart.isEmpty || pathPart.startsWith("//") || UriSchemePattern.findFirstIn(pathPart).isDefined then None
    else
      val decoded = java.net.URLDecoder.decode(pathPart.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8)
      val root = java.nio.file.Paths.get(rootPath).toAbsolutePath.normalize()
      val source = root.resolve(sourcePath).normalize()
      val candidate =
        if decoded.startsWith("/") then root.resolve(decoded.drop(1))
        else source.getParent.resolve(decoded)
      val normalized = candidate.normalize()
      Option.when(normalized.startsWith(root))(root.relativize(normalized).toString.replace('\\', '/'))

  def excerpt(path: String, lines: Vector[String], maxChars: Int, section: String): String =
    require(maxChars > 0, "maxChars must be positive")
    val visible = visibleLines(lines)
    val selected =
      if section.trim.isEmpty then visible
      else
        val allHeadings = headings(path, lines)
        val heading = allHeadings.find(_.title.equalsIgnoreCase(section.trim))
          .getOrElse(throw new IllegalArgumentException(s"Markdown heading not found in $path: $section"))
        val endLine = allHeadings.find(h => h.line > heading.line && h.level <= heading.level).map(_.line).getOrElse(Int.MaxValue)
        visible.filter((lineNumber, _) => lineNumber >= heading.line && lineNumber < endLine)
    val text = selected
      .filterNot((_, line) => SetextHeadingPattern.findFirstIn(line).isDefined)
      .map((_, line) => plainText(line))
      .filter(_.nonEmpty)
      .mkString(" ")
    if text.length <= maxChars then text else s"${text.take(maxChars).trim}…"
