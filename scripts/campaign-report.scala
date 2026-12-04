//> using scala 3.8.4
//> using dep com.lihaoyi::upickle:4.3.2
//> using dep com.lihaoyi::os-lib:0.11.5

// Campaign report for the long-horizon benchmark (docs/benchmark/long-horizon-protocol.md).
//
//   scala-cli run scripts/campaign-report.scala -- [--root <dir>] [--control <arm>] [--treatment <arm>]
//
// Reads every run under <root>/runs and prints per-run rows, per-arm aggregates and the pre-registered
// decision rule. score.json is never modified: the contamination adjudication happens here, by the rule
// pre-registered in the protocol (§9.1), and every dropped flag is listed.

import scala.math.Ordering.Double.TotalOrdering

case class Run(
    id: String,
    task: String,
    arm: String,
    rep: Int,
    solved: Boolean,
    timedOut: Boolean,
    regressions: Int,
    tampering: Int,
    falseDone: Boolean,
    cost: Double,
    wall: Double,
    turns: Double,
    input: Double,
    output: Double,
    cache: Double,
    peakPrompt: Option[Double],
    growth: Option[Double],
    reasoning: Option[Double],
    repeatTargets: Option[Double],
    droppedFlags: List[String],
    keptFlags: List[String]
)

def num(o: ujson.Obj, k: String): Option[Double] = o.value.get(k).flatMap(_.numOpt)
def bool(o: ujson.Obj, k: String): Boolean = o.value.get(k).exists {
  case ujson.Bool(b) => b
  case ujson.Null    => false
  case ujson.Str(s)  => s.nonEmpty && s != "false"
  case ujson.Num(n)  => n != 0
  case _             => false
}
def str(o: ujson.Obj, k: String): Option[String] = o.value.get(k).flatMap(_.strOpt)
def arr(o: ujson.Obj, k: String): List[String] =
  o.value.get(k).collect { case ujson.Arr(a) => a.toList.flatMap(_.strOpt) }.getOrElse(Nil)

def readRun(dir: os.Path, root: os.Path, targetRepo: os.Path): Option[Run] =
  val sj = dir / "score.json"
  if !os.exists(sj) then None
  else
    val o = scala.util.Try(ujson.read(os.read(sj))).toOption.collect { case x: ujson.Obj => x }
    o.flatMap { s =>
      val id = str(s, "run_id").getOrElse(dir.last)
      // adjudication: a flag counts only if the path exists on disk or lies under a root the agent must not read
      val forbidden = List(root / "base", root / "head", root / "runs", targetRepo).map(_.toString)
      val flags = arr(s, "contamination")
      val (kept, dropped) = flags.partition { f =>
        val path = f.dropWhile(_ != ' ').trim
        forbidden.exists(path.startsWith) || os.exists(os.Path(path, os.pwd))
      }
      val sig = scala.util.Try(ujson.read(os.read(dir / "signals.jsonl").linesIterator.toList.last)).toOption
        .collect { case x: ujson.Obj => x }
        .filter(_.value.get("type").flatMap(_.strOpt).contains("session"))
      Some(
        Run(
          id = id,
          task = str(s, "task").getOrElse("?"),
          arm = str(s, "arm").getOrElse("?"),
          rep = num(s, "rep").map(_.toInt).getOrElse(0),
          solved = bool(s, "solved"),
          timedOut = bool(s, "timed_out"),
          regressions = num(s, "regression_count").map(_.toInt).getOrElse(0),
          tampering = arr(s, "test_tampering").size,
          falseDone = bool(s, "false_done"),
          cost = num(s, "cost_usd").getOrElse(0.0),
          wall = num(s, "wall_seconds").getOrElse(0.0),
          turns = num(s, "turns").getOrElse(0.0),
          input = num(s, "input_tokens").getOrElse(0.0),
          output = num(s, "output_tokens").getOrElse(0.0),
          cache = num(s, "cache_read_tokens").getOrElse(0.0),
          peakPrompt = sig.flatMap(x => x.value.get("peakPromptTokens").flatMap(_.numOpt)),
          growth = sig.flatMap(x => x.value.get("growthTokens").flatMap(_.numOpt)),
          reasoning = sig.flatMap(x => x.value.get("reasoningTokens").flatMap(_.numOpt)),
          repeatTargets = sig.flatMap(x => x.value.get("repeatTargets").flatMap(_.numOpt)),
          droppedFlags = dropped,
          keptFlags = kept
        )
      )
    }

def median(xs: Seq[Double]): Option[Double] =
  if xs.isEmpty then None
  else
    val s = xs.sorted
    val n = s.size
    Some(if n % 2 == 1 then s(n / 2) else (s(n / 2 - 1) + s(n / 2)) / 2)

def fmt(d: Option[Double], digits: Int = 2): String =
  d.fold("-")(v => String.format(s"%.${digits}f", v))

@main def report(args: String*): Unit =
  def opt(name: String, dflt: String): String =
    args.sliding(2).collectFirst { case Seq(n, v) if n == name => v }.getOrElse(dflt)
  val root = os.Path(opt("--root", sys.props("user.home") + "/agent-eval-long"), os.pwd)
  val control = opt("--control", "ms-plain")
  val treatment = opt("--treatment", "ms-skill")
  val targetRepo = os.Path(opt("--target", sys.props("user.home") + "/IdeaProjects/my/graph-explorer"), os.pwd)
  val runsDir = root / "runs"
  if !os.exists(runsDir) then
    println(s"no runs under $runsDir")
    sys.exit(1)
  val allRuns = os.list(runsDir).filter(os.isDir).flatMap(d => readRun(d, root, targetRepo)).sortBy(r => (r.task, r.arm, r.rep))
  // rep 9 is the pre-registered pilot/smoke rep: recorded, never evidence (protocol §9)
  val (pilots, runs) = allRuns.partition(_.rep == 9)
  if runs.isEmpty then
    println(s"no campaign runs (reps 1..8) under $runsDir")
    sys.exit(1)

  if pilots.nonEmpty then
    println(s"# Pilots (rep 9, not evidence)\n")
    for r <- pilots do
      println(s"- ${r.id}: solved=${r.solved} cost=${fmt(Some(r.cost), 3)} wall=${fmt(Some(r.wall), 0)} turns=${fmt(Some(r.turns), 0)}")
    println()

  println(s"# Campaign report — ${runs.size} scored runs under $runsDir\n")
  println("| run | task | arm | rep | solved | regr | tamper | cost USD | wall s | turns | peak ctx | growth | repeat |")
  println("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
  for r <- runs do
    println(
      s"| ${r.id} | ${r.task} | ${r.arm} | ${r.rep} | ${if r.solved then "yes" else if r.timedOut then "timeout" else "no"} | ${r.regressions} | ${r.tampering} | ${fmt(Some(r.cost), 3)} | ${fmt(Some(r.wall), 0)} | ${fmt(Some(r.turns), 0)} | ${fmt(r.peakPrompt, 0)} | ${fmt(r.growth, 0)} | ${fmt(r.repeatTargets, 0)} |"
    )

  val dropped = runs.flatMap(r => r.droppedFlags.map(f => s"${r.id}: $f"))
  println("\n## Contamination adjudication (pre-registered rule)\n")
  if dropped.isEmpty then println("no flags dropped or raised")
  else
    println("Dropped as false positives (path does not exist and is not under a forbidden root):")
    dropped.foreach(d => println(s"- $d"))
  val kept = runs.filter(_.keptFlags.nonEmpty)
  if kept.nonEmpty then
    println("\nCounted as real contamination:")
    kept.foreach(r => println(s"- ${r.id}: ${r.keptFlags.mkString(", ")}"))

  println("\n## Per arm\n")
  println("| arm | n | solved | false_done | regressions | test tampering | median cost | median wall s | median turns | median peak ctx |")
  println("|---|---|---|---|---|---|---|---|---|---|")
  for (arm, name) <- List(control -> "control", treatment -> "treatment") do
    val rs = runs.filter(_.arm == arm)
    if rs.nonEmpty then
      println(
        s"| $name ($arm) | ${rs.size} | ${rs.count(_.solved)}/${rs.size} | ${rs.count(_.falseDone)} | ${rs.map(_.regressions).sum} | ${rs.map(_.tampering).sum} | ${fmt(median(rs.map(_.cost)), 3)} | ${fmt(median(rs.map(_.wall)), 0)} | ${fmt(median(rs.map(_.turns)), 0)} | ${fmt(median(rs.flatMap(_.peakPrompt)), 0)} |"
      )

  println("\n## Token medians per arm\n")
  println("| arm | input | output | cache-read | reasoning | input+output share of cost |")
  println("|---|---|---|---|---|---|")
  for (arm, name) <- List(control -> "control", treatment -> "treatment") do
    val rs = runs.filter(_.arm == arm)
    if rs.nonEmpty then
      val priceIn = 0.30 / 1e6
      val priceOut = 1.20 / 1e6
      val priceCache = 0.006 / 1e6
      val costIO = rs.map(r => r.input * priceIn + r.output * priceOut)
      println(
        s"| $name | ${fmt(median(rs.map(_.input)), 0)} | ${fmt(median(rs.map(_.output)), 0)} | ${fmt(median(rs.map(_.cache)), 0)} | ${fmt(median(rs.flatMap(_.reasoning)), 0)} | ${fmt(median(costIO), 3)} of ${fmt(median(rs.map(_.cost)), 3)} |"
      )

  println("\n## Paired by task (median over reps)\n")
  println("| task | control cost | treatment cost | cost ratio | control solved | treatment solved |")
  println("|---|---|---|---|---|---|")
  for task <- runs.map(_.task).distinct.sorted do
    val c = runs.filter(r => r.task == task && r.arm == control)
    val t = runs.filter(r => r.task == task && r.arm == treatment)
    val (cc, tc) = (median(c.map(_.cost)), median(t.map(_.cost)))
    val ratio = for a <- cc; b <- tc; if a > 0 yield b / a
    println(
      s"| $task | ${fmt(cc, 3)} | ${fmt(tc, 3)} | ${ratio.fold("-")(r => fmt(Some(r)))} | ${c.count(_.solved)}/${c.size} | ${t.count(_.solved)}/${t.size} |"
    )

  val cAll = runs.filter(_.arm == control)
  val tAll = runs.filter(_.arm == treatment)
  println("\n## Decision (protocol §8: quality is a gate, not a term)\n")
  val qualityWorse = tAll.count(_.solved) < cAll.count(_.solved) ||
    tAll.map(_.regressions).sum > cAll.map(_.regressions).sum
  val costWin = for a <- median(cAll.map(_.cost)); b <- median(tAll.map(_.cost)) yield b < a
  val ctxWin = for a <- median(cAll.flatMap(_.peakPrompt)); b <- median(tAll.flatMap(_.peakPrompt)) yield b < a
  if cAll.isEmpty || tAll.isEmpty then println("- incomplete: both arms need at least one scored run")
  else if qualityWorse then
    println("- **no win**: the treatment arm's quality gates are worse, so no cost advantage counts")
  else if costWin.getOrElse(false) && ctxWin.getOrElse(false) then
    println("- **H1 supported**: equal-or-better quality with both lower cost and lower peak context")
  else if costWin.getOrElse(false) then
    println("- **partial**: lower cost at equal quality, but peak context is not lower")
  else println("- **H0 not rejected**: no cost advantage at equal quality")
  println("\nTwo reps per arm is a paired read, not a significance test (§8).")
