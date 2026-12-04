//> using scala 3.8.4
//> using dep com.lihaoyi::upickle:4.3.2
//> using dep com.lihaoyi::os-lib:0.11.5

// Why did the skill arm cost more? Reads the stored DSH transcripts and prints, per run: turn shape
// (steps, bash, scala-cli, mill, MCP, edits), whether the skill was actually USED (a bash command
// running repl-bridge.scala, as opposed to merely listing or reading its files), the long single-call
// steps that look like freezes, and output-token volume.
//
//   scala-cli run scripts/skill-engagement.scala -- [--root <runs dir>]

import scala.collection.mutable
import scala.util.Try

case class Row(
    run: String, task: String, arm: String,
    steps: Int, calls: Int, bash: Int, scalaCli: Int, mill: Int, mcp: Int, edits: Int, subagents: Int,
    replRuns: Int, skillContact: Int, longCalls: Int, longest: Double,
    output: Double, cost: Double, solved: Boolean)

def obj(v: ujson.Value): ujson.Obj = v match
  case o: ujson.Obj => o
  case _            => ujson.Obj()

def scan(dir: os.Path): Option[Row] =
  val tr = dir / "transcript.jsonl"
  if !os.exists(tr) then None
  else
    var steps, calls, bash, scalaCli, mill, mcp, edits, subagents, replRuns, skillContact, longCalls = 0
    var longest = 0.0
    val start = mutable.HashMap.empty[Int, Double]
    val end = mutable.HashMap.empty[Int, Double]

    for line <- os.read.lines(tr) do
      Try(ujson.read(line)).toOption.map(obj).foreach { e =>
        val data = obj(e.value.getOrElse("data", ujson.Obj()))
        val time = e.value.get("time").flatMap(_.numOpt).getOrElse(0.0)
        e.value.get("type").flatMap(_.strOpt) match
          case Some("step/start") =>
            steps += 1
            data.value.get("step").flatMap(_.numOpt).foreach(s => start(s.toInt) = time)
          case Some("step/end") =>
            data.value.get("step").flatMap(_.numOpt).foreach(s => end(s.toInt) = time)
          case Some("tool/call") =>
            calls += 1
            val name = data.value.get("name").flatMap(_.strOpt).getOrElse("")
            val raw = data.value.get("arguments").flatMap(_.strOpt).getOrElse("")
            val cmd = Try(ujson.read(raw)).toOption.map(obj).flatMap(_.value.get("command")).flatMap(_.strOpt).getOrElse("")
            if raw.contains("scala-repl") then skillContact += 1
            name match
              case "bash" =>
                bash += 1
                if cmd.contains("scala-cli") then scalaCli += 1
                if cmd.contains("mill") then mill += 1
                // USED means the bridge was EXECUTED. `stat`/`ls`/`cat` on its path is not usage, and counting it
                // as such overstates engagement badly: the first version of this script reported 1 of 7 when the
                // truth was 0 of 7.
                val head = cmd.trim.split("\n").headOption.getOrElse("").trim
                val inspection = head.startsWith("stat ") || head.startsWith("ls ") || head.startsWith("cat ") ||
                  head.startsWith("head ") || head.startsWith("tail ") || head.startsWith("file ")
                val runsBridge = (cmd.contains("repl-bridge.scala") && cmd.contains("scala-cli")) ||
                  cmd.contains("./scala_repl_add") || head.startsWith("scala_repl_add")
                if runsBridge && !inspection then replRuns += 1
              case "edit" | "write" => edits += 1
              case "subagent"       => subagents += 1
              case n if n.startsWith("mcp__") => mcp += 1
              case _ => ()
          case _ => ()
      }

    for (step, s) <- start do
      val d = end.get(step).map(e => (e - s) / 1000.0).getOrElse(0.0)
      if d > 120.0 then longCalls += 1
      if d > longest then longest = d

    val sc = dir / "score.json"
    val score = if os.exists(sc) then Try(ujson.read(os.read(sc))).toOption.map(obj) else None
    val output = score.flatMap(_.value.get("output_tokens")).flatMap(_.numOpt).getOrElse(0.0)
    val cost = score.flatMap(_.value.get("cost_usd")).flatMap(_.numOpt).getOrElse(0.0)
    val solved = score.exists(_.value.get("solved").flatMap(_.boolOpt).contains(true))
    // run ids are `<task>-<arm>-<rep>` where both task and arm contain hyphens: take the labels from score.json
    val id = dir.last
    val task = score.flatMap(_.value.get("task")).flatMap(_.strOpt).getOrElse(id)
    val arm = score.flatMap(_.value.get("arm")).flatMap(_.strOpt).getOrElse(id)
    Some(Row(id, task, arm, steps, calls, bash, scalaCli, mill, mcp,
      edits, subagents, replRuns, skillContact, longCalls, longest, output, cost, solved))

def medianOf(xs: Seq[Double]): String =
  if xs.isEmpty then "-"
  else
    val s = xs.sorted
    val n = s.size
    val m = if n % 2 == 1 then s(n / 2) else (s(n / 2 - 1) + s(n / 2)) / 2
    "%.1f".format(m)

@main def engagement(args: String*): Unit =
  val rootArg = args.sliding(2).collectFirst { case Seq("--root", v) => v }
    .getOrElse(sys.props("user.home") + "/agent-eval-long")
  val dirs = os.list(os.Path(rootArg, os.pwd) / "runs").filter(os.isDir)
  val rows = dirs.flatMap(scan).sortBy(r => (r.task, r.arm, r.run))
  println(s"# Skill engagement and turn shape — ${rows.size} runs\n")
  println("| run | solved | steps | calls | bash | scala-cli | mill | mcp | edits | subagents | repl exec | longest call s | >120s | output tok | cost |")
  println("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
  for r <- rows do
    println(s"| ${r.run} | ${if r.solved then "yes" else "no"} | ${r.steps} | ${r.calls} | ${r.bash} | ${r.scalaCli} | ${r.mill} | ${r.mcp} | ${r.edits} | ${r.subagents} | ${r.replRuns} | ${r.longest.toInt} | ${r.longCalls} | ${r.output.toInt} | ${"%.3f".format(r.cost)} |")

  println("\n## Per task and arm (median)\n")
  println("| task | arm | runs | repl execs | skill-contact calls | steps | bash | mcp | edits | subagent calls | output tok | cost |")
  println("|---|---|---|---|---|---|---|---|---|---|---|---|")
  for
    task <- rows.map(_.task).distinct.sorted
    arm <- rows.map(_.arm).distinct.sorted
    rs = rows.filter(r => r.task == task && r.arm == arm)
    if rs.nonEmpty
  do
    println(s"| $task | $arm | ${rs.size} | ${rs.map(_.replRuns).sum} | ${rs.map(_.skillContact).sum} | ${medianOf(rs.map(_.steps.toDouble))} | ${medianOf(rs.map(_.bash.toDouble))} | ${medianOf(rs.map(_.mcp.toDouble))} | ${medianOf(rs.map(_.edits.toDouble))} | ${medianOf(rs.map(_.subagents.toDouble))} | ${medianOf(rs.map(_.output))} | ${medianOf(rs.map(_.cost))} |")

  val skill = rows.filter(_.arm == "ms-skill")
  println(s"\n## Engagement verdict\n")
  println(s"- treatment runs: ${skill.size}")
  println(s"- executed the bridge (repl-bridge / scala_repl_add in a bash command): ${skill.count(_.replRuns > 0)}")
  for r <- skill.filter(_.replRuns > 0) do println(s"  - ${r.run}: ${r.replRuns} executions")
  println(s"- touched skill files without executing the bridge: ${skill.count(r => r.replRuns == 0 && r.skillContact > 0)}")
  println(s"- no skill contact at all: ${skill.count(r => r.replRuns == 0 && r.skillContact == 0)}")
  val long = rows.filter(_.longCalls > 0)
  println(s"\n- runs with a single call over 120s: ${long.size}")
  for r <- long do println(s"  - ${r.run}: ${r.longCalls} long call(s), longest ${r.longest.toInt}s, subagent calls ${r.subagents}")
