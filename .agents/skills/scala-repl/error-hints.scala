/** Turns a failed evaluation's compile error into a short hint. Pure: error text in, hint text out; the one effect
  * (running the follow-up program in the REPL) is injected as `run`, so tests need no REPL. Shared by the bridge.
  */
object ErrorHints:
  enum Request:
    case Member(receiver: String, name: String, isObject: Boolean)
    case Name(name: String)
    /** `x.m()` where m is a value (a Map, a Seq): the parentheses call its apply. */
    case Applied(expr: String, kind: String)

  val MaxHintChars = 400

  private val NotAMember = """(?:value|method|type|object|class)\s+(\S+)\s+is not a member of\s+([^\n]+)""".r.unanchored
  private val NotFound = """Not found:\s+(?:type\s+|value\s+)?([A-Za-z_][A-Za-z0-9_]*)""".r.unanchored
  private val KindPrefix = """^(?:object|class|trait|enum|package|case class)\s+""".r
  private val MissingApplyArg = """missing argument for parameter \w+ of method apply in trait (\w+)""".r.unanchored
  private val SourceLine = """^\s*\d+ \|(.*)$""".r
  private val CaretLine = """^\s*\|( *)(\^+)\s*$""".r
  private val ApiLine = """^(?:lazy val|def|val|case class)\s+([A-Za-z_][A-Za-z0-9_]*)""".r

  /** The receiver's name and whether the error is about the object (companion) side. */
  private def receiverOf(text: String): Option[(String, Boolean)] =
    val cut = text.split(" - did you mean|, but could be made available", 2).head.trim
    val isObject = cut.startsWith("object ") || cut.endsWith(".type")
    // keep type arguments and tuples ("Vector[scala.meta.X]", "(String, Int)"): the library lookup parses them
    val bare = KindPrefix.replaceFirstIn(cut, "").stripSuffix(".type").trim
    Some(bare).filter(b => b.nonEmpty && b.length < 300 && !b.contains('\n')).map(_ -> isObject)

  /** The source the caret marks: the expression after "N |" covered by the "^^^" under it. */
  private def marked(error: String): Option[String] =
    error.linesIterator.toVector.sliding(2).collectFirst {
      case Vector(SourceLine(code), CaretLine(pad, carets)) if pad.length + carets.length <= code.length =>
        code.substring(pad.length, pad.length + carets.length)
    }

  def parse(error: String): Option[Request] =
    error match
      case MissingApplyArg(owner) =>
        marked(error).filter(_.endsWith("()")).map(_.stripSuffix("()")).filter(_.nonEmpty).map { expr =>
          Request.Applied(expr, owner match
            case "MapOps" => "a Map"
            case "SeqOps" | "IndexedSeqOps" => "a Seq"
            case "SetOps" => "a Set"
            case _ => "a value")
        }
      case NotAMember(name, receiver) => receiverOf(receiver).map((r, obj) => Request.Member(r, name.stripPrefix("`").stripSuffix("`"), obj))
      case NotFound(name) => Some(Request.Name(name))
      case _ => None

  private val NoPlusNeeded = Set("String", "Int", "Long", "Double", "Float", "Short", "Byte", "Char", "BigInt", "BigDecimal", "Unit")
  private val Qualified = """\b(?:[a-z_][a-z0-9_]*\.)+(?=[A-Z])""".r

  /** Hints that need no REPL: "+" on a value that is not a String or a number is string concatenation in disguise.
    * Unit is left to the library lookup, which says the call returned nothing. */
  def local(request: Request): Option[String] = request match
    case Request.Applied(expr, kind) =>
      Some(s"$expr is $kind, not a method: () calls its apply. Drop the () → $expr")
    case Request.Member(receiver, "+", false) =>
      val short = Qualified.replaceAllIn(receiver.trim, "")
      val base = short.takeWhile(c => c != '[' && c != '(').trim
      if short.isEmpty || short.startsWith("(") || NoPlusNeeded(base) then None
      else Some(s"""$short has no +: use s"...$$x..." or x.toString + "..."""")
    case _ => None

  private def lit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  /** The Scala program that prints the hint; semanticIndex and TypeDescription are preloaded in every session. */
  def program(request: Request, bound: Seq[String]): String = request match
    case Request.Member(receiver, name, isObject) =>
      s"println(TypeDescription.near(semanticIndex, ${lit(receiver)}, ${lit(name)}, 5, $isObject))"
    case Request.Applied(_, _) => "()"
    case Request.Name(name) =>
      s"println(TypeDescription.nearNames(semanticIndex, ${lit(name)}, Vector(${bound.distinct.map(lit).mkString(", ")})))"

  /** Whole lines up to the cap; a first line longer than the cap is cut. */
  def cap(text: String, max: Int = MaxHintChars): String =
    val lines = text.linesIterator.toVector
    val kept = lines.foldLeft(Vector.empty[String]) { (acc, line) =>
      val size = acc.map(_.length + 1).sum + line.length
      if size <= max then acc :+ line else acc
    }
    if kept.nonEmpty then kept.mkString("\n") else text.take(max - 1) + "…"

  /** Names the preloaded API defines, read from repl-init.scala, for "Not found" suggestions. */
  def apiNames(initText: String): Vector[String] =
    initText.linesIterator.flatMap(l => ApiLine.findFirstMatchIn(l).map(_.group(1))).toVector.distinct

  /** None when the error is not a wrong member or name, when the follow-up fails, or when it finds nothing close. */
  def hint(error: String, bound: Seq[String], run: String => Option[String]): Option[String] =
    parse(error).flatMap(r => local(r).orElse(run(program(r, bound)))).map(_.trim).filter(_.nonEmpty).map(cap(_))