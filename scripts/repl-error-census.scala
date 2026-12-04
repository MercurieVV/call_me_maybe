//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep com.lihaoyi::upickle:4.4.3

// Count REPL evaluations in stored worker transcripts and how many failed with "not a member" / "Not found",
// plus how many evaluations passed before the next success.
//
//   scala-cli run scripts/repl-error-census.scala -- --out docs/benchmark/repl-error-census.md --claude <dir of runs with transcripts/> --dsh <dir of runs with transcript.jsonl>
//
// Two transcript shapes: Claude Code sessions (assistant tool_use / user tool_result) and dsh sessions
// (tool/call / tool/result). An evaluation is a call whose command runs scala_repl_add init|continue.

import scala.util.Try

enum Outcome:
  case Ok, NotAMember, NotFound, OtherCompile, BridgeRefusal, OtherError

case class Call(id: String, command: String)
case class Eval(id: String, outcome: Outcome)
case class RunStats(run: String, source: String, evals: Vector[Eval])

val evalCommand = """scala_repl_add\s+(init|continue)\b""".r

def textOf(v: ujson.Value): String = v match
  case ujson.Str(s) => s
  case ujson.Arr(items) => items.map(textOf).mkString("\n")
  case ujson.Obj(fields) => fields.get("text").map(textOf).orElse(fields.get("content").map(textOf)).getOrElse("")
  case _ => ""

def classify(result: String): Outcome =
  if result.contains("Reading a .scala source directly is disabled") then Outcome.BridgeRefusal
  else if result.contains("is not a member of") then Outcome.NotAMember
  else if """Not found: """.r.findFirstIn(result).isDefined then Outcome.NotFound
  else if result.contains("Scala REPL evaluation failed") then Outcome.OtherCompile
  else if result.contains("scala-repl-bridge:") then Outcome.OtherError
  else Outcome.Ok

def parse(line: String): Option[ujson.Obj] = Try(ujson.read(line)).toOption.collect { case o: ujson.Obj => o }

def contentBlocks(o: ujson.Obj): Vector[ujson.Value] =
  o.value.get("message").flatMap(_.objOpt).flatMap(_.value.get("content")).flatMap(_.arrOpt).toVector.flatMap(_.value)

// (calls, results by call id) for one transcript file, in file order
def events(path: os.Path): (Vector[Call], Map[String, String]) =
  val objs = os.read.lines(path).iterator.flatMap(parse).toVector
  val calls = objs.flatMap { o =>
    o.value.get("type").map(_.str) match
      case Some("tool/call") =>
        val d = o("data")
        val args = d("arguments").str
        Vector(Call(d("callId").str, Try(ujson.read(args).obj.get("command").map(_.str).getOrElse(args)).getOrElse(args)))
      case Some("assistant") =>
        contentBlocks(o).collect {
          case b: ujson.Obj if b.value.get("type").exists(_.str == "tool_use") =>
            Call(b("id").str, b("input").objOpt.flatMap(_.value.get("command")).map(textOf).getOrElse(""))
        }
      case _ => Vector.empty
  }
  val results = objs.flatMap { o =>
    o.value.get("type").map(_.str) match
      case Some("tool/result") =>
        val m = o("data")("message")
        Vector(m("source")("callId").str -> textOf(m("content")))
      case Some("user") =>
        contentBlocks(o).collect {
          case b: ujson.Obj if b.value.get("type").exists(_.str == "tool_result") =>
            b("tool_use_id").str -> textOf(b.value.getOrElse("content", ujson.Str("")))
        }
      case _ => Vector.empty
  }
  (calls.distinctBy(_.id), results.toMap)

def statsFor(run: String, source: String, files: Vector[os.Path]): RunStats =
  val evals = files.flatMap { f =>
    val (calls, results) = Try(events(f)).getOrElse((Vector.empty, Map.empty))
    calls.filter(c => evalCommand.findFirstIn(c.command).isDefined).flatMap(c =>
      results.get(c.id).map(r => Eval(c.id, classify(r))))
  }.distinctBy(_.id)
  RunStats(run, source, evals)

// evaluations spent from each failure until the next success (1 = the very next evaluation succeeded)
def recoveries(evals: Vector[Eval], kinds: Set[Outcome]): Vector[Option[Int]] =
  evals.zipWithIndex.collect { case (e, i) if kinds(e.outcome) =>
    evals.drop(i + 1).indexWhere(_.outcome == Outcome.Ok) match
      case -1 => None
      case n => Some(n + 1)
  }

def pct(n: Int, d: Int): String = if d == 0 then "-" else f"${100.0 * n / d}%.1f%%"

def table(rows: Vector[RunStats]): Vector[String] =
  val total = rows.map(_.evals.size).sum
  def n(o: Outcome) = rows.flatMap(_.evals).count(_.outcome == o)
  def row(label: String, count: Int) = s"| $label | $count (${pct(count, total)}) |"
  val target = Set(Outcome.NotAMember, Outcome.NotFound)
  val rec = rows.flatMap(r => recoveries(r.evals, target))
  val solved = rec.flatten
  val mean = if solved.isEmpty then "-" else f"${solved.sum.toDouble / solved.size}%.2f"
  Vector(
    s"| runs with evaluations | ${rows.count(_.evals.nonEmpty)} of ${rows.size} |",
    s"| evaluations | $total |",
    row("ok", n(Outcome.Ok)),
    row("not a member", n(Outcome.NotAMember)),
    row("Not found", n(Outcome.NotFound)),
    row("other compile error", n(Outcome.OtherCompile)),
    row("bridge refusal (.scala read)", n(Outcome.BridgeRefusal)),
    row("other bridge error", n(Outcome.OtherError)),
    row("member/name failures (phase 2 target)", n(Outcome.NotAMember) + n(Outcome.NotFound)),
    s"| evaluations until next success after such a failure, mean | $mean (${solved.size} recovered, ${rec.size - solved.size} never) |")

@main def census(args: String*): Unit =
  def opt(name: String): Option[String] = args.sliding(2).collectFirst { case Seq(n, v) if n == name => v }
  val claudeRoot = os.Path(opt("--claude").getOrElse("/nonexistent"), os.pwd)
  val dshRoot = os.Path(opt("--dsh").getOrElse(sys.props("user.home") + "/agent-eval-long/runs"), os.pwd)
  val out = os.Path(opt("--out").getOrElse("docs/benchmark/repl-error-census.md"), os.pwd)

  val claudeRuns = if os.isDir(claudeRoot) then os.list(claudeRoot).filter(os.isDir).sortBy(_.last).toVector else Vector.empty
  val claude = claudeRuns.map { r =>
    val t = r / "transcripts"
    val files = if os.isDir(t) then os.walk(t).filter(_.ext == "jsonl").toVector else Vector.empty
    statsFor(r.last, "claude", files)
  }
  val dshRuns = if os.isDir(dshRoot) then os.list(dshRoot).filter(os.isDir).sortBy(_.last).toVector else Vector.empty
  val dsh = dshRuns.map(r => statsFor(r.last, "dsh", Vector(r / "transcript.jsonl").filter(os.exists)))

  val sections = Vector(
    "Claude bench runs" -> claude,
    "dsh long-horizon runs, all" -> dsh,
    "dsh arm skill-nomcp (REPL only)" -> dsh.filter(_.run.contains("-skill-nomcp-")),
    "dsh arm skill (REPL plus MCP)" -> dsh.filter(r => r.run.contains("-skill-") && !r.run.contains("-nomcp-")))
  val md =
    Vector("# REPL error census", "",
      "Generated by `scripts/repl-error-census.scala`. No model spend: stored transcripts only.", "",
      "An evaluation is a tool call running `scala_repl_add init|continue`; its outcome comes from the paired tool result.", "") ++
    sections.flatMap { (name, rows) => Vector(s"## $name", "", "| metric | value |", "|---|---|") ++ table(rows) :+ "" } ++
    Vector("## All sources", "", "| metric | value |", "|---|---|") ++ table(claude ++ dsh) :+ ""
  os.write.over(out, md.mkString("\n") + "\n", createFolders = true)
  println(md.mkString("\n"))
