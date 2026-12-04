//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.5

// Preserve every run's logs in one durable place, independent of the run tree the harness rewrites.
//
//   scala-cli run scripts/archive-runs.scala -- [--root <experiment root>] [--out <dir>]
//
// Copies, per run: score.json, run.json, transcript.jsonl, signals.jsonl, agent-stderr.log, final.diff,
// the REPL session log if the arm started one, and the raw DSH session stream (zstd) from ~/.dsh/sessions.
// Writes <out>/index.md so a later reader can find a run without knowing the harness layout.

import scala.util.Try

case class Item(name: String, path: Option[os.Path], bytes: Long)

def sizeOf(p: os.Path): Long = Try(os.size(p)).getOrElse(0L)

def dshSession(runName: String): Option[os.Path] =
  val base = os.home / ".dsh" / "sessions"
  if !os.exists(base) then None
  else
    os.list(base).filter(_.last.contains(runName)).sortBy(d => -(if os.exists(d) then os.mtime(d) else 0L)).headOption
      .flatMap(d => os.walk(d).find(p => p.last.startsWith("session.v3.jsonl")))
      .orElse(os.list(base).filter(_.last.contains(runName)).flatMap(d => os.walk(d).toList)
        .find(p => p.last.startsWith("session.v3.jsonl")))

@main def archiveRuns(args: String*): Unit =
  def opt(name: String, dflt: String): String =
    args.sliding(2).collectFirst { case Seq(n, v) if n == name => v }.getOrElse(dflt)
  val root = os.Path(opt("--root", sys.props("user.home") + "/agent-eval-long"), os.pwd)
  val out = os.Path(opt("--out", root.toString + "/logs"), os.pwd)
  val runsDir = root / "runs"
  if !os.exists(runsDir) then
    println(s"no runs under $runsDir")
    sys.exit(1)

  val rows = scala.collection.mutable.ArrayBuffer.empty[(String, List[Item])]
  for rd <- os.list(runsDir).filter(os.isDir).sortBy(_.last) do
    val dest = out / rd.last
    val wanted = List(
      "score.json" -> (rd / "score.json"),
      "run.json" -> (rd / "run.json"),
      "transcript.jsonl" -> (rd / "transcript.jsonl"),
      "signals.jsonl" -> (rd / "signals.jsonl"),
      "agent-stderr.log" -> (rd / "agent-stderr.log"),
      "final.diff" -> (rd / "final.diff")
    )
    val replLogs =
      val s = rd / "repo" / ".repl-session"
      if os.exists(s) then os.list(s).filter(_.ext == "log").map(p => s"repl-${p.last}" -> p) else Nil
    val items = (wanted ++ replLogs).map { case (name, src) =>
      if os.exists(src) && os.isFile(src) then
        os.makeDir.all(dest)
        os.copy.over(src, dest / name)
        Item(name, Some(dest / name), sizeOf(src))
      else Item(name, None, 0L)
    } ++ dshSession(rd.last).toList.map { src =>
      os.makeDir.all(dest)
      os.copy.over(src, dest / "dsh-session.jsonl.zstd")
      Item("dsh-session.jsonl.zstd", Some(dest / "dsh-session.jsonl.zstd"), sizeOf(src))
    }
    rows += rd.last -> items

  val total = rows.map(_._2.map(_.bytes).sum).sum
  val index = out / "index.md"
  os.makeDir.all(out)
  val md = new StringBuilder
  md ++= s"# Archived run logs\n\nSource: `$runsDir`\n\n"
  md ++= s"${rows.size} runs, ${"%.1f".format(total / 1024.0 / 1024.0)} MiB copied.\n\n"
  md ++= "| run | files | score | transcript | dsh session | repl log |\n|---|---|---|---|---|---|\n"
  for (name, items) <- rows do
    def has(n: String) = if items.exists(i => i.name.startsWith(n) && i.path.isDefined) then "yes" else "-"
    val bytes = "%.1f".format(items.map(_.bytes).sum / 1024.0)
    md ++= s"| [$name]($name/) | ${bytes} KiB | ${has("score.json")} | ${has("transcript.jsonl")} | ${has("dsh-session")} | ${has("repl-")} |\n"
  os.write.over(index, md.toString)
  println(s"archived ${rows.size} runs into $out (${"%.1f".format(total / 1024.0 / 1024.0)} MiB)")
  println(s"index: $index")
