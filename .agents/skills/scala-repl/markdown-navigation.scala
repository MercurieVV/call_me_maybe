object MarkdownNavigation:
  final case class Heading(path: String, line: Int, level: Int, title: String)
  final case class Link(path: String, line: Int, label: String, target: String)

  final case class Document(path: String, lines: Vector[String]):
    lazy val headings: Vector[Heading] = MarkdownNavigation.headings(path, lines)
    lazy val links: Vector[Link] = MarkdownNavigation.links(path, lines)

    def findHeader(title: String): Option[Section] =
      headings.find(_.title.equalsIgnoreCase(title.trim)).map(Section(this, _))

    def findHeaders(regex: String): Vector[Section] =
      val rx = regex.r
      headings.filter(h => rx.findFirstIn(h.title).isDefined).map(Section(this, _))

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

  private val FencePattern = """^ {0,3}(`{3,}|~{3,}).*$""".r
  private val AtxHeadingPattern = """^ {0,3}(#{1,6})[ \t]+(.+?)\s*#*\s*$""".r
  private val SetextHeadingPattern = """^ {0,3}(=+|-+)\s*$""".r
  private val InlineLinkPattern = """!?\[([^\]]*)\]\(\s*(?:<([^>]+)>|([^\s)]+))(?:\s+["'][^)]*["'])?\s*\)""".r
  private val ReferenceDefinitionPattern = """^ {0,3}\[([^\]]+)\]:\s*(?:<([^>]+)>|(\S+))(?:\s+.*)?$""".r
  private val ReferenceUsePattern = """!?\[([^\]]+)\](?:\[([^\]]*)\])?""".r
  private val UriSchemePattern = """^[A-Za-z][A-Za-z0-9+.-]*:""".r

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
