//> using scala 3.8.4
//> using dep ch.epfl.scala::tasty-query:1.8.0
//> using dep io.github.mercurievv::scalasemantic-core:0.9.1
//> using dep io.circe::circe-parser:0.14.14
//> using dep io.circe::circe-generic:0.14.14
//> using file repl-error-census.scala
//> using file ../.agents/skills/scala-repl/describe.scala
//> using file ../.agents/skills/scala-repl/library-types.scala
//> using file ../.agents/skills/scala-repl/extensions.scala
//> using file ../.agents/skills/scala-repl/error-hints.scala

// Offline hit rate of the library member hint: for every recorded "not a member" failure in stored worker transcripts,
// build the hint the bridge would append (library lookup only; no project index in these transcripts) and check whether
// a member it names is used by the next successful evaluation but not by the failed one. No model spend.
//
//   scala-cli run scripts/repl-hint-hitrate.scala --main-class hitrate -- --out docs/benchmark/repl-hint-hitrate.md \
//     --claude <dir of runs with transcripts/> --dsh <dir of runs with transcript.jsonl>

final case class Step(command: String, result: String, outcome: Outcome)
final case class HintCase(run: String, receiver: String, wrong: String, hint: String, hintNames: Vector[String], used: Vector[String], fixed: Boolean, usedAnywhere: Boolean)

def stepsOf(files: Vector[os.Path]): Vector[Step] =
  files.flatMap { f =>
    val (calls, results) = scala.util.Try(events(f)).getOrElse((Vector.empty, Map.empty))
    calls.filter(c => evalCommand.findFirstIn(c.command).isDefined).flatMap(c => results.get(c.id).map(r => Step(c.command, r, classify(r))))
  }.distinctBy(s => (s.command, s.result))

private val MemberLine = """^(?:lazy val|def|val|var|given|type|class|trait|object)\s+(?:\w+\.)?([^\s\[(:=]+)""".r

private val ExtLine = """^ext\s+(?:\[[^\]]*\])?\([^)]*\)\s+def\s+([^\s\[(:=]+)""".r
private val TupleFix = """x\._(\d)\.(\w+)""".r
private val PlusFix = """\bx\.(toString)\b""".r

/** Names a hint offers: member lines, extension lines, and the fixes of the one-line hints (x._2.until, x.toString). */
def hintNames(hint: String): Vector[String] =
  val fixes = hint.linesIterator.take(1).flatMap(l => TupleFix.findAllMatchIn(l).flatMap(m => Vector("_" + m.group(1), m.group(2))) ++ PlusFix.findAllMatchIn(l).map(_.group(1))).toVector
  val members = hint.linesIterator.drop(1).flatMap(l => ExtLine.findFirstMatchIn(l).orElse(MemberLine.findFirstMatchIn(l)).map(_.group(1))).toVector
  (fixes ++ members).distinct

def mentions(code: String, name: String): Boolean =
  val quoted = java.util.regex.Pattern.quote(name)
  s"(?<![\\w$$])$quoted(?![\\w$$])".r.findFirstIn(code).isDefined

val noIndex = new com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex(Vector.empty)

def casesOf(run: String, steps: Vector[Step]): Vector[HintCase] =
  steps.zipWithIndex.collect { case (s, i) if s.outcome == Outcome.NotAMember => (s, i) }.flatMap { (failed, i) =>
    ErrorHints.parse(failed.result).collect { case ErrorHints.Request.Member(receiver, wrong, isObject) =>
      // the hint the bridge would append: the REPL-free rules first, then the library lookup (no project index in the transcripts)
      val hint = ErrorHints.local(ErrorHints.Request.Member(receiver, wrong, isObject)).getOrElse(TypeDescription.near(noIndex, receiver, wrong, 5, isObject))
      val names = hintNames(hint)
      val fix = steps.drop(i + 1).find(_.outcome == Outcome.Ok)
      val used = fix.toVector.flatMap(f => names.filter(n => mentions(f.command, n) && !mentions(failed.command, n)))
      val anywhere = fix.exists(f => names.exists(mentions(f.command, _)))
      HintCase(run, receiver, wrong, hint, names, used, used.nonEmpty, anywhere)
    }
  }

@main def hitrate(args: String*): Unit =
  def opt(name: String): Option[String] = args.sliding(2).collectFirst { case Seq(n, v) if n == name => v }
  val claudeRoot = os.Path(opt("--claude").getOrElse("/nonexistent"), os.pwd)
  val dshRoot = os.Path(opt("--dsh").getOrElse(sys.props("user.home") + "/agent-eval-long/runs"), os.pwd)
  val out = os.Path(opt("--out").getOrElse("docs/benchmark/repl-hint-hitrate.md"), os.pwd)
  val claudeRuns = if os.isDir(claudeRoot) then os.list(claudeRoot).filter(os.isDir).sortBy(_.last).toVector else Vector.empty
  val dshRuns = if os.isDir(dshRoot) then os.list(dshRoot).filter(os.isDir).sortBy(_.last).toVector else Vector.empty
  val claude = claudeRuns.flatMap { r =>
    val t = r / "transcripts"
    casesOf(r.last, stepsOf(if os.isDir(t) then os.walk(t).filter(_.ext == "jsonl").toVector else Vector.empty))
  }
  val dsh = dshRuns.flatMap(r => casesOf(r.last, stepsOf(Vector(r / "transcript.jsonl").filter(os.exists))))
  val all = claude ++ dsh
  def pct(n: Int, d: Int) = if d == 0 then "-" else f"${100.0 * n / d}%.1f%%"
  def row(label: String, cs: Vector[HintCase]) =
    s"| $label | ${cs.size} | ${cs.count(_.hint.nonEmpty)} | ${cs.count(_.fixed)} | ${pct(cs.count(_.fixed), cs.size)} | ${cs.count(_.usedAnywhere)} |"
  val byReceiver = all.groupBy(c => LibraryTypes.parseType(c.receiver).map(_.head).getOrElse(c.receiver)).toVector.sortBy(-_._2.size)
  val md = Vector(
    "# Library member hint: offline hit rate", "",
    "Generated by `scripts/repl-hint-hitrate.scala`. No model spend: stored transcripts only.", "",
    "A case is a recorded \"not a member\" failure. The hint is what the bridge appends for the error's receiver type (`ErrorHints.local`, then `TypeDescription.near`: tuple elements, near members, extension methods)",
    "(library lookup only; the transcripts have no project index). It is a hit when a member it names appears in the next",
    "successful evaluation and not in the failed one. Loose hit: a hinted member name appears anywhere in the next successful", "evaluation (it may also have been in the failed one).", "",
    "| source | failures | with a hint | hit | hit rate | loose hit |", "|---|---|---|---|---|---|",
    row("Claude bench runs", claude), row("dsh long-horizon runs", dsh), row("all", all), "",
    "## By receiver type", "", "| receiver | failures | with a hint | hit |", "|---|---|---|---|") ++
    byReceiver.map((r, cs) => s"| `$r` | ${cs.size} | ${cs.count(_.hint.nonEmpty)} | ${cs.count(_.fixed)} |") ++
    Vector("", "## Cases", "", "| run | receiver | wrong member | hint names | used by the next success |", "|---|---|---|---|---|") ++
    all.map(c => s"| ${c.run} | `${c.receiver.take(70)}` | `${c.wrong}` | ${c.hintNames.mkString(", ")} | ${if c.used.isEmpty then (if c.hint.isEmpty then "(no hint)" else "-") else c.used.mkString(", ")} |") :+ ""
  os.write.over(out, md.mkString("\n") + "\n", createFolders = true)
  println(md.take(12).mkString("\n"))