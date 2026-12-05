//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.10
//> using dep com.lihaoyi::ujson:4.4.3

// Benchmark runner for docs/benchmark/tiered-agent-protocol.md (sections 3, 5, 6, 8, 9).
//
//   scala-cli run scripts/bench-run.scala -- run --arm <B0|T2> --phase <recon|task1|smoke> --rep <n> --work <dir>
//        [--cap-usd 0.6] [--model sonnet] [--resume-from <recon runDir>] [--dry-run]
//   scala-cli run scripts/bench-run.scala -- score --run <runDir>     (re-score, no LLM)
//   scala-cli run scripts/bench-run.scala -- ledger                   (spend so far)
//
// Layout: pure core (prompts, argument vectors, transcript parsing, cost, scoring) first, then the
// boundary (processes, files, the claude CLI), then main. Failures are Either[String, _].

import scala.util.Try

type R[A] = Either[String, A]

// ---- constants -----------------------------------------------------------------------------------
val ProjectRoot = os.Path(sys.env.getOrElse("BENCH_PROJECT", "/Users/viktorskalinins/IdeaProjects/my/call_me_maybe"))
val TargetRepo = os.Path(sys.env.getOrElse("BENCH_TARGET", "/Users/viktorskalinins/IdeaProjects/my/graph-explorer"))
val StartCommit = "8de661c"
val ImplCommit = "e864d70"
val PlanPath = "docs/superpowers/plans/2026-11-16-source-changes.md"
val Ceiling = 18.00 // 5.50 + 0.60 describe/hints phase 4 + 1.20 persistent-worker phase 4 (raised 2026-12-04) + 1.30 typed-footprint 2026-12-04 + 2.00 md/build 2026-12-04 + 2.70 task123 rerun 2026-12-05 + 2.20 split/compact 2026-12-05 + 2.50 compaction rerun 2026-12-05
val QuotaLimit = 0.85
val BenchDir = ProjectRoot / "docs" / "benchmark" / "tiered-agent"
val LedgerFile = BenchDir / "ledger.jsonl"
val GoldFile = BenchDir / "recon-8de661c.json"
val SkillDir = ProjectRoot / ".agents" / "skills" / "scala-repl"
val ReplAdd = SkillDir / "scala_repl_add"
// the bridge, repl-init and describe/extension files all load from the directory of the scala_repl_add that is called
def replAddOf(skillDir: os.Path): os.Path = skillDir / "scala_repl_add"
def expandHome(p: String): String = if p.startsWith("~/") then os.home.toString + p.drop(1) else p
val SpecFiles = Vector(
  "domain/code/common/test/src/graphx/domain/code/common/TextDiffSuite.scala",
  "ui/common/test/src/graphx/ui/common/MarksSuite.scala")
val HiddenCommands = Vector(Vector("mill", "--no-daemon", "domain.code.common.test"), Vector("mill", "--no-daemon", "ui.common.test"), Vector("mill", "--no-daemon", "__.test"))
val PrepareCommand = Vector("mill", "--no-daemon", "__.compile", "+", "__.test.compile", "+", "__.semanticDbData", "+", "scalaSemanticWriteClasspath")

// ---- small JSON helpers --------------------------------------------------------------------------
def obj(kv: (String, ujson.Value)*): ujson.Obj = ujson.Obj.from(kv)
def num(d: Double): ujson.Value = ujson.Num(d)
def arr(xs: Iterable[ujson.Value]): ujson.Value = ujson.Arr.from(xs)
def strs(xs: Iterable[String]): ujson.Value = ujson.Arr.from(xs.map(s => ujson.Str(s): ujson.Value))
def numObj(m: Map[String, Double]): ujson.Value = ujson.Obj.from(m.toVector.sortBy(_._1).map((k, v) => k -> num(v)))
def parseJson(s: String): Option[ujson.Value] = Try(ujson.read(s)).toOption
extension (v: ujson.Value)
  def get(k: String): Option[ujson.Value] = v.objOpt.flatMap(_.get(k))
  def getStr(k: String): Option[String] = v.get(k).flatMap(_.strOpt)
  def getNum(k: String): Option[Double] = v.get(k).flatMap(_.numOpt)

// ---- domain --------------------------------------------------------------------------------------
enum Arm:
  case B0, T2, T2F, B1, F, P, H
  def worker: Boolean = this == T2 || this == T2F || chain
  // persistent-worker phase 4 chain arms: F fresh per phase, P one session/worker/REPL, H like P plus handoff and a new worker per phase
  def chain: Boolean = this == F || this == P || this == H
  def keepsRepl: Boolean = this == P || this == H
  def mcp: Boolean = this == B0 || this == B1
enum Phase(val tag: String):
  case Recon extends Phase("recon")
  case Task1 extends Phase("task1")
  case Task123 extends Phase("task123")
  case Smoke extends Phase("smoke")
  case SmokeRecon extends Phase("smoke-recon")
  // editing phases: the parent edits the target repo and the hidden specs score it
  def editing: Boolean = this == Task1 || this == Task123

val EdOld = "ED-old"
val EdNew = "ED-new"
// ED-split: ED-new with one fresh session per plan task (handoff file between them); ED-compact: ED-new with Claude Code auto-compaction forced to fire near 90K tokens
val EdSplit = "ED-split"
val EdCompact = "ED-compact"
// ED-split-compact: ED-split with auto-compaction forced in every session; ED-compact and ED-split-compact carry the tool instructions in --append-system-prompt (a compaction summarises the conversation, not the system prompt)
val EdSplitCompact = "ED-split-compact"
// CLAUDE_AUTOCOMPACT_PCT_OVERRIDE is a percentage of (window - output reserve): Haiku reports a 1,000,000 window, so 9 puts the threshold near 88K tokens (probe 2026-12-05: compact_boundary at pre_tokens 99,874 after a 14K tool result on top of an 85.7K prompt)
val CompactPct = "9"
// the handoff the model writes at the end of a task (split arm); the runner reads it, archives it in the run dir and removes it so the next session can Write it without a prior Read
val HandoffRel = os.RelPath(".repl-session/handoff.md")
final case class Cfg(arm: Arm, phase: Phase, rep: Int, work: os.Path, capUsd: Double, model: String, dryRun: Boolean, resumeFrom: Option[os.Path], skillDir: os.Path = SkillDir,
    qset: String = "A", chainId: String = "", pos: Int = 1, isLast: Boolean = true, steer: Boolean = false, workerEffort: Option[String] = None, variant: String = ""):
  // typed-footprint arms D and QI (both use the current skill): D = no worker, the parent evaluates in the REPL itself; QI = worker with the query index in its definition
  def direct: Boolean = variant == "D" || variant == "DJ" || variant == "DM"
  def preload: Boolean = variant == "QI" || variant == "QJ"
  // typed arms DJ and QJ (hand-back and JSON hypotheses): the index keeps its `.json` line; QJ also gets the compact hand-back (code as eval references) in the worker text
  def json: Boolean = variant == "DJ" || variant == "QJ" || variant == "DM" || edNew
  def compact: Boolean = variant == "QJ"
  // typed arm M (MCP-direct): arm B0 plus a parent hook; no worker, no REPL, the parent may call only mcp__scala-semantic__* tools
  def mcpOnly: Boolean = variant == "M"
  // typed task1 editing arms (parent-direct, no worker, fresh session): ED-old = skill snapshot pre-typed-20261204, the parent edits and verifies with Bash mill;
  // ED-new = current skill and query index, Bash mill refused by the hook so verification goes through the REPL's compile/test helpers. No other refusal in either arm.
  def edit: Boolean = variant == EdOld || variant == EdNew || split || autoCompact
  def edNew: Boolean = variant == EdNew || split || autoCompact
  // ED-split: one session per plan task; ED-compact: one session, auto-compaction forced near 90K
  def split: Boolean = variant == EdSplit || variant == EdSplitCompact
  def autoCompact: Boolean = variant == EdCompact || variant == EdSplitCompact
  def sysInstr: Boolean = autoCompact // tool instructions go to --append-system-prompt instead of the user prompt
  def noWorker: Boolean = direct || mcpOnly || edit
// kind: generic scorer for sets whose ids have no dedicated scorer (record | records | pathset); hint: the answer format shown in the prompt
final case class Question(id: String, text: String, gold: ujson.Value, alt: Option[ujson.Value] = None, kind: String = "", hint: String = "")
final case class Meta(runId: String, cfg: Cfg, repo: os.Path, sessionId: String, wallSeconds: Double, prepSeconds: Double,
    warmSeconds: Double, claudeExit: Int, startedAt: String, removedEnv: Vector[String], removedPath: Vector[String], quotaBefore: Option[Double] = None)

def parseFlags(args: List[String]): R[Map[String, String]] = args match
  case Nil => Right(Map.empty)
  case "--dry-run" :: t => parseFlags(t).map(_ + ("dry-run" -> "true"))
  case "--smoke" :: t => parseFlags(t).map(_ + ("smoke" -> "true"))
  case "--steer" :: t => parseFlags(t).map(_ + ("steer" -> "true"))
  case k :: v :: t if k.startsWith("--") => parseFlags(t).map(_ + (k.drop(2) -> v))
  case other => Left(s"bad arguments near: ${other.mkString(" ")}")

def need(f: Map[String, String], k: String): R[String] = f.get(k).toRight(s"missing --$k")

def parseCfg(f: Map[String, String]): R[Cfg] =
  for
    arm <- need(f, "arm").flatMap(a => Try(Arm.valueOf(a)).toEither.left.map(_ => s"unknown arm $a (B0|T2|T2F|B1|F|P|H)"))
    phase <- need(f, "phase").flatMap {
      case "recon" => Right(Phase.Recon)
      case "task1" => Right(Phase.Task1)
      case "task123" => Right(Phase.Task123)
      case "smoke" => Right(Phase.Smoke)
      case "smoke-recon" => Right(Phase.SmokeRecon)
      case p => Left(s"unknown phase $p")
    }
    rep <- need(f, "rep").flatMap(r => r.toIntOption.toRight(s"bad --rep $r"))
    work <- need(f, "work").map(w => os.Path(w, os.pwd))
    cap <- f.get("cap-usd").fold(Right(0.6))(c => c.toDoubleOption.toRight(s"bad --cap-usd $c"))
  yield
    val (capUsd, model) = phase match
      case Phase.Smoke => (0.02, "haiku")
      case Phase.SmokeRecon => (0.08, "haiku")
      case _ => (cap, f.getOrElse("model", "sonnet"))
    Cfg(arm, phase, rep, work, capUsd, model,
      f.contains("dry-run"), f.get("resume-from").map(p => os.Path(p, os.pwd)), f.get("skill-dir").map(p => os.Path(expandHome(p), os.pwd)).getOrElse(SkillDir),
      f.getOrElse("set", "A"), f.getOrElse("chain-id", ""), f.get("pos").flatMap(_.toIntOption).getOrElse(1), f.get("last").forall(_ != "false"),
      f.contains("steer"), f.get("worker-effort"), f.getOrElse("variant", ""))

// ---- prompts (pure) ------------------------------------------------------------------------------
val Hints = Map(
  "Q1" -> "JSON array of signature strings, e.g. \"def f(x: Int): Int\"",
  "Q2" -> "JSON array of case names",
  "Q3" -> "JSON object {\"symbol\": ..., \"at\": \"path:line\", \"fields\": [\"name: Type\", ...]}",
  "Q4" -> "JSON array of {\"call\": ..., \"at\": \"path:line\", \"in\": enclosing method}",
  "Q5" -> "JSON array of {\"step\": ..., \"at\": \"path:line\", \"in\": enclosing method}, in order",
  "Q6" -> "JSON array of caller methods (empty array if there are none)",
  "Q7" -> "JSON object mapping \"<module dir> [main]\" or \"<module dir> [test]\" (module dir as a repo-relative path such as ui/common) to a count; omit zero entries",
  "Q8" -> "JSON array of repo-relative paths")

def selectedQuestions(phase: Phase, qs: Vector[Question]): Vector[Question] =
  if phase == Phase.Smoke then qs.filter(_.id == "Q1") else qs

def reconPrompt(phase: Phase, qs: Vector[Question]): String =
  val sel = selectedQuestions(phase, qs)
  val head = if phase == Phase.Smoke then "Answer Q1 only.\n" else "Answer the questions below about this Scala project.\n"
  val body = sel.map(q => s"${q.id}. ${q.text}\n   Answer format: ${if q.hint.nonEmpty then q.hint else Hints.getOrElse(q.id, "JSON value")}").mkString("\n")
  val keys = sel.map(q => "\"" + q.id + "\": ...").mkString("{", ", ", "}")
  s"$head\n$body\n\nRules: file:line answers must be 1-based \"path:line\" with repo-relative paths. Your final message must contain exactly one fenced json block of the form $keys and nothing else that looks like a json block."

def planParts(plan: String): (String, String) =
  val lines = plan.linesIterator.toVector
  val first = lines.indexWhere(_.startsWith("### Task"))
  val t1 = lines.indexWhere(_.matches("""^### Task 1\b.*"""))
  val t2 = lines.indexWhere(_.matches("""^### Task 2\b.*"""))
  val header = if first < 0 then "" else lines.take(first).mkString("\n")
  val task = if t1 < 0 then "" else lines.slice(t1, if t2 < 0 then lines.size else t2).mkString("\n")
  (header, task)

def task1Prompt(plan: String): String =
  val (h, t) = planParts(plan)
  s"Implement Task 1 of the plan below. The plan was written before the code; follow it. Do not commit.\n\n$h\n\n$t"

// the plan's tasks `from` to `to` (their "### Task n" sections, up to the heading of task to + 1 or the end)
def planTasks(plan: String, from: Int, to: Int): String =
  val lines = plan.linesIterator.toVector
  val a = lines.indexWhere(_.matches(raw"^### Task $from\b.*"))
  val b = lines.indexWhere(_.matches(raw"^### Task ${to + 1}\b.*"))
  if a < 0 then "" else lines.slice(a, if b < 0 then lines.size else b).mkString("\n")

// task123: ONE prompt, one fresh session, the plan header plus its tasks 1 to 3 (task 4 is the browser page and docs: not part of the session); nothing says which docs to read
def task123Prompt(plan: String): String =
  val (h, _) = planParts(plan)
  s"Implement Tasks 1, 2 and 3 of the plan below, in this order, one after the other. The plan was written before the code; follow it. Do not commit.\n\n$h\n\n${planTasks(plan, 1, 3)}"

// ED-split: the session for plan task n of 1..3 (a fresh session each): plan header + that task's section + the previous session's handoff; tasks 1 and 2 end by writing the handoff file
val SplitTasks = Vector(1, 2, 3)
def splitWriteRule(n: Int, repo: os.Path): String =
  if n < SplitTasks.last then s"\n\nWhen Task $n is done, write a handoff of at most 15 lines to ${repo / HandoffRel} with the Write tool: what is done, changed files, open issues, useful REPL bindings and helpers you saved (saveHelper and note may also be used). A later session reads it. Then stop." else ""
def task123SplitPrompt(plan: String, n: Int, repo: os.Path, handoff: Option[String], inSystem: Boolean = false): String =
  val (h, _) = planParts(plan)
  val prev = handoff.fold("")(t => s"\n\nHandoff from the previous session (the earlier tasks are done in the repository; the Scala REPL session is still running, with what that session saved):\n$t")
  val write = if inSystem then "" else splitWriteRule(n, repo) // ED-split-compact: the rule is in the system prompt
  s"Implement Task $n of the plan below. The plan was written before the code; follow it. Do not commit. This is one session of a series: earlier sessions did the earlier tasks, later ones do the later tasks.\n\n$h\n\n${planTasks(plan, n, n)}$prev$write"

val FreshWorker = " Spawn a NEW investigator subagent for each question (or small group of related questions); never reuse or message an earlier one. Put a short digest of the facts already established (names, symbols, file:line) in each new investigator's prompt. The REPL session stays warm across investigators, so a new investigator may reuse values published earlier; tell it so."
val McpOnlySuffix = "\n\nNo subagents, no file reading; use the scala-semantic MCP tools. They report 0-based lines; add 1 when you quote file:line."
def armSuffix(arm: Arm, phase: Phase): String = (arm, phase) match
  case (Arm.B0, _) => "\n\nscala-semantic MCP reports 0-based line numbers; add 1 when you quote file:line."
  case (Arm.B1, _) => "\n\nscala-semantic MCP reports 0-based line numbers; add 1 when you quote file:line. You may chain several scala-semantic calls inside one REPL script."
  case (Arm.T2, Phase.Task1) =>
    "\n\nRetrieval (search, usages, signatures, reading code you do not change) goes through the investigator subagent. Use Read/Edit/Write only for files you change and Bash only to run mill."
  case (Arm.T2, _) =>
    "\n\nYou cannot read the repository yourself. Delegate every lookup to the investigator subagent. Quote file:line as 1-based."
  case (Arm.T2F, Phase.Task1) =>
    "\n\nRetrieval (search, usages, signatures, reading code you do not change) goes through investigator subagents. Use Read/Edit/Write only for files you change and Bash only to run mill." + FreshWorker
  case (Arm.T2F, _) =>
    "\n\nYou cannot read the repository yourself. Delegate every lookup to investigator subagents. Quote file:line as 1-based." + FreshWorker
  case (Arm.F | Arm.P | Arm.H, _) => "" // chain arms: chainSuffix

// chain arms (docs/plans/persistent-worker.md phase 4)
val MsgHow = "SendMessage is a deferred tool: load it first with ToolSearch (query \"select:SendMessage\") if it is not in your tool list."
// D (direct): no investigator; the parent calls scala_repl_add itself, the session is already warm (warmRepl runs before claude), the query index comes from the skill's query-index.txt
def directSuffix(replAdd: os.Path, index: String): String =
  val line = "\n"
  line + line + "You cannot read the repository with Read, Grep, Glob or shell text tools (grep, cat, sed, find), and there are no subagents. Look everything up yourself with scala_repl_add. Quote file:line as 1-based.\n" +
    "The REPL session is already started and initialized: do not call start, status or init. Call it by its absolute path with a quoted heredoc and nothing else on the command (no cd, no env prefix, no pipes, no redirects):\n" +
    s"$replAdd continue --require refs -- <<'SCALA'\nprintln(members(\"Marks\"))\nprintln(callersOf(\"Marks.add\", depth = 2, scope = \"main\"))\nSCALA\n" +
    "Print several queries in one evaluation. Typed queries, use them before anything else:\n" + index

// query-index.txt carries one line about `.json`; the arms without it (D, QI) drop that line so they stay the round 4 arms
val JsonIndexMarker = "Rows as JSON:"
def indexFor(cfg: Cfg, raw: String): String =
  if cfg.json then raw else raw.linesIterator.filterNot(_.startsWith(JsonIndexMarker)).mkString("\n")

// investigator.md now hands back code as eval references; the arms without the compact hand-back (QI) get the round 4 text
val LegacyReturn = "## What to return\n\n- the requested data with source locations (file and line) where they exist\n- the exact Scala you ran, so the parent can re-run or extend it\n- diagnostics when something was missing, ambiguous, or failed\n- targeted excerpts rather than whole files or datasets\n\nNever return a decision, a ranking, or a summary of what the parent should do.\nWhen the data admits several readings, say which readings it admits and stop.\n"
def workerBaseFor(cfg: Cfg, text: String): R[String] =
  val at = text.indexOf("## What to return")
  if cfg.compact then Right(text)
  else if at < 0 then Left("investigator.md has no '## What to return' section")
  else Right(text.take(at) + LegacyReturn)

// typed task1 editing arms: the same task prompt, no worker; the parent edits with Read/Edit/Write and may look things up in the REPL.
// ED-old verifies with Bash mill (old skill, no index); ED-new gets the query index and verifies with compile/test (Bash mill is refused by the hook)
def editSuffix(cfg: Cfg, index: String): String =
  val replAdd = replAddOf(cfg.skillDir)
  val call = if cfg.edNew then "println(members(\"Marks\"))\nprintln(callersOf(\"Marks.add\", depth = 2, scope = \"main\"))" else "println(describe(\"Marks\"))"
  "\n\nThere are no subagents. Edit files with Edit or Write (Read a file before you change it). For lookups (symbols, usages, signatures, Markdown) the Scala REPL is available through scala_repl_add. " +
    "The REPL session is already started and initialized: do not call start, status or init. Call it by its absolute path with a quoted heredoc and nothing else on the command (no cd, no env prefix, no pipes, no redirects):\n" +
    s"$replAdd continue --require refs -- <<'SCALA'\n$call\nSCALA\n" +
    s"Print several queries in one evaluation. $replAdd help lists what is preloaded.\n" +
    (if cfg.edNew then
       "Bash mill is refused. Verify from the REPL: compile(\"module\") and test(\"module\", only = \"Suite\") (module names as in the plan commands, e.g. domain.code.common, ui.common; \"still running\" = call again). " +
         "For Markdown use the md helpers (mdOutline, mdSection, mdFind, ...) instead of cat or grep on .md files. Typed queries:\n" + index
     else "Verify with Bash mill, as the plan says.")

def chainSuffix(cfg: Cfg, index: String = ""): String =
  val base = "\n\nYou cannot read the repository yourself. Delegate every lookup to the investigator subagent. Quote file:line as 1-based."
  cfg.arm match
    case Arm.F if cfg.edit => editSuffix(cfg, index)
    case Arm.F if cfg.direct => directSuffix(replAddOf(cfg.skillDir), index)
    case Arm.P if cfg.pos == 1 =>
      base + " Spawn one investigator and keep it: for every later question, in this turn and in later turns of this conversation, re-use that same investigator with SendMessage instead of spawning another. " + MsgHow
    case Arm.P =>
      base + " Re-use the SAME investigator you used earlier in this conversation: send it these questions with SendMessage; do not spawn a new one. Its REPL session and what it learned are still there. " + MsgHow
    case Arm.H =>
      val first =
        if cfg.pos == 1 then " Spawn one investigator."
        else " The investigator from the earlier part of this conversation is retired: do not message it. Spawn a NEW investigator subagent and put the handoff digest you received from the previous one into its first prompt, saying that the REPL session is warm and that helpers() and notes() list what was saved."
      val handoff =
        if cfg.isLast then ""
        else " When you have all the answers, before your final message, send that investigator (SendMessage) a handoff request: save any helper (saveHelper) or note (note) worth keeping for later questions about this repository, then reply with a 5-10 line digest only (helpers saved, notes added, open questions). Wait for the digest and keep it. Your final message, written after the digest arrives, must contain the json block."
      base + first + handoff + " " + MsgHow
    case _ => base

// ---- claude command line (pure) -------------------------------------------------------------------
def disallowed(arm: Arm, phase: Phase, direct: Boolean = false): Vector[String] = ((arm, phase) match
  case (Arm.B0 | Arm.B1, _) => Vector("Task", "Agent", "Bash(scala_repl_add:*)", "Bash(scala-cli:*)")
  case (Arm.T2F, _) => Vector("SendMessage", "WebSearch", "WebFetch")
  case (Arm.T2 | Arm.F | Arm.P | Arm.H, _) => Vector("WebSearch", "WebFetch") // the parent restriction is a PreToolUse hook (writeHook), not a deny rule: a deny rule would also strip the worker
  ) ++ (if direct then Vector("Agent", "Task", "SendMessage") else Vector.empty) // typed arms D and M: no worker exists, so a deny rule is safe

// explicit allow list: in -p mode every tool that needs permission is otherwise denied
def allowed(arm: Arm, phase: Phase, skillDir: os.Path = SkillDir, direct: Boolean = false): Vector[String] =
  val shell = Vector("Bash(mill:*)", "Bash(grep:*)", "Bash(sed:*)", "Bash(cat:*)", "Bash(ls:*)", "Bash(find:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)")
  val edits = if phase.editing then Vector("Edit", "Write") else Vector.empty
  val tier = arm match
    case Arm.B0 => Vector("mcp__scala-semantic")
    case Arm.B1 => Vector("mcp__scala-semantic", "REPL")
    case Arm.T2 | Arm.T2F | Arm.F | Arm.P | Arm.H => Vector("Bash(" + replAddOf(skillDir).toString + ":*)")
  val chainTools = if arm.chain && !direct then Vector("SendMessage", "ToolSearch") else Vector.empty
  tier ++ chainTools ++ Vector("Read", "Grep", "Glob") ++ edits ++ shell

// T2 parent restriction: block these tools unless the call comes from a subagent (hook input carries agent_id only then)
def hookMatcher(phase: Phase, edit: Boolean = false): String = if edit then "Bash" else if phase == Phase.Task1 then "Grep|Glob" else "Bash|Read|Grep|Glob|Edit|Write|NotebookEdit"
val HookTemplate = """#!/bin/bash
input=$(cat)
if printf '%s' "$input" | grep -q '"agent_id"'; then
  if [ "@STEER@" = "1" ]; then
    # typed-footprint H3: text tools and Read on .scala are refused for the worker; the REPL call itself is never refused
    tool=$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)
    cmd=$(printf '%s' "$input" | jq -r '.tool_input.command // empty' 2>/dev/null)
    fp=$(printf '%s' "$input" | jq -r '.tool_input.file_path // empty' 2>/dev/null)
    deny=0
    case "$tool" in
      Read) case "$fp" in *.scala) deny=1;; esac ;;
      Bash)
        case "$cmd" in
          *scala_repl_add*) ;;
          *)
            if printf '%s' "$cmd" | grep -Eq '(^|[[:space:];|&(])(grep|rg|cat|sed|head|tail|awk|less|more|find|wc|bat|xargs)([[:space:]]|$)'; then
              if printf '%s' "$cmd" | grep -q '\.scala' || ! printf '%s' "$cmd" | grep -Eq '\.(md|json|conf|ya?ml|txt|sbt|sc|xml|toml|properties|log|csv|sh)([^A-Za-z0-9]|$)'; then deny=1; fi
            fi ;;
        esac ;;
    esac
    if [ "$deny" = 1 ]; then
      echo steer >> "@LOG@"
      cat "@MSG@" >&2
      exit 2
    fi
  fi
  echo allow >> "@LOG@"
  # REPL heredoc calls: approve past Claude Code's brace/quote shell check (the same hook for every arm)
  if [ -x "@APPROVE@" ]; then printf '%s' "$input" | "@APPROVE@"; fi
  exit 0
fi
if [ -n "@EDIT@" ]; then
  # typed task1 arms ED-old and ED-new: the parent edits and verifies itself. REPL heredoc calls are approved (as in arm D); the only refusal is
  # Bash mill in ED-new (verification goes through compile/test in the REPL). Everything else, Read/Edit/Write/Grep/Glob included, is untouched.
  tool=$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)
  cmd=$(printf '%s' "$input" | jq -r '.tool_input.command // empty' 2>/dev/null)
  if [ "$tool" = "Bash" ]; then
    case "$cmd" in
      "@REPLADD@ "*)
        first=$(printf '%s\n' "$cmd" | head -n 1 | sed -E "s/<<'[A-Za-z_][A-Za-z0-9_]*'[[:space:]]*$//")
        case "$first" in
          *';'*|*'&'*|*'|'*|*'<'*|*'>'*|*'`'*|*'$('*) ;;
          *)
            echo allow >> "@LOG@"
            if [ -x "@APPROVE@" ]; then printf '%s' "$input" | "@APPROVE@"; fi
            exit 0 ;;
        esac
        echo allow >> "@LOG@"
        exit 0 ;;
    esac
    if [ "@EDIT@" = "new" ] && printf '%s' "$cmd" | grep -Eq '(^|[[:space:];|&(/"])mill[w]?([[:space:]"]|$)'; then
      echo block >> "@LOG@"
      echo "Blocked: Bash mill is off for this task. Verify from the REPL: compile(\"module\") and test(\"module\", only = \"Suite\"); testsOf(\"module\") lists suites without running them (scala_repl_add help mdbuild)." >&2
      exit 2
    fi
  fi
  echo allow >> "@LOG@"
  exit 0
fi
if [ "@MCPONLY@" = "1" ]; then
  # typed arm M: the parent may call only the scala-semantic MCP tools; Bash, Read, Grep, Glob, Edit, Write and everything else are refused
  tool=$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)
  case "$tool" in
    mcp__scala-semantic__*) echo allow >> "@LOG@"; exit 0 ;;
  esac
  echo block >> "@LOG@"
  echo "Blocked: only the scala-semantic MCP tools (mcp__scala-semantic__*) may be used; Bash, Read, Grep, Glob and subagents are off." >&2
  exit 2
fi
if [ "@DIRECT@" = "1" ]; then
  # typed arm D: the parent may run scala_repl_add (absolute path first, one simple command line, heredoc body is data) and nothing else
  tool=$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)
  cmd=$(printf '%s' "$input" | jq -r '.tool_input.command // empty' 2>/dev/null)
  if [ "$tool" = "Bash" ]; then
    case "$cmd" in
      "@REPLADD@ "*)
        first=$(printf '%s\n' "$cmd" | head -n 1 | sed -E "s/<<'[A-Za-z_][A-Za-z0-9_]*'[[:space:]]*$//")
        case "$first" in
          *';'*|*'&'*|*'|'*|*'<'*|*'>'*|*'`'*|*'$('*) ;;
          *)
            echo allow >> "@LOG@"
            if [ -x "@APPROVE@" ]; then printf '%s' "$input" | "@APPROVE@"; fi
            exit 0 ;;
        esac ;;
    esac
  fi
  echo block >> "@LOG@"
  echo "Blocked: you may only run @REPLADD@ (absolute path, quoted heredoc, nothing chained). Reading the repository and other tools are off; use the typed queries in the REPL." >&2
  exit 2
fi
echo block >> "@LOG@"
echo "Blocked: the parent agent may not use this tool. Delegate lookups to the investigator subagent." >&2
exit 2
"""

val SteerMessage = "Blocked: text search and Read on .scala are off for this task. Use the typed SemanticDB queries in scala_repl_add instead (one line per item, no source text): " +
  "callersOf(name, depth, scope), callPath(from, to), refCounts(name), testsReferencing(names*), members(name), enumCases(name), fields(name), subtypes(name), whereIs(name). " +
  "Run scala_repl_add help queries for the details."

def writeHook(cfg: Cfg, repo: os.Path, runDir: os.Path): R[Unit] =
  if !cfg.arm.worker && !cfg.mcpOnly then Right(())
  else attempt("write hook") {
    val script = runDir / "hook.sh"
    val msg = runDir / "steer-message.txt"
    os.write.over(msg, SteerMessage + "\n")
    os.write.over(script, HookTemplate.replace("@LOG@", (runDir / "hook.log").toString).replace("@APPROVE@", (SkillDir / "hooks" / "approve-repl-heredoc.sh").toString)
      .replace("@STEER@", if cfg.steer then "1" else "0").replace("@MSG@", msg.toString)
      .replace("@DIRECT@", if cfg.direct then "1" else "0").replace("@EDIT@", if !cfg.edit then "" else if cfg.edNew then "new" else "old").replace("@MCPONLY@", if cfg.mcpOnly then "1" else "0").replace("@REPLADD@", replAddOf(cfg.skillDir).toString))
    os.perms.set(script, "rwxr-xr-x")
    val settings = obj("hooks" -> obj("PreToolUse" -> arr(Vector(obj("matcher" -> hookMatcher(cfg.phase, cfg.edit),
      "hooks" -> arr(Vector(obj("type" -> "command", "command" -> script.toString))))))))
    os.write.over(repo / ".claude" / "settings.json", ujson.write(settings, indent = 2), createFolders = true)
  }

def hookCounts(runDir: os.Path): ujson.Value =
  val ls = if os.exists(runDir / "hook.log") then os.read.lines(runDir / "hook.log").toVector else Vector.empty
  obj("allow" -> ls.count(_ == "allow"), "block" -> ls.count(_ == "block"))

def mcpConfig(arm: Arm, repo: os.Path): ujson.Value = arm match
  case Arm.B0 | Arm.B1 => obj("mcpServers" -> obj("scala-semantic" -> obj("command" -> "scalasemantic-mcp", "args" -> strs(Vector("serve", repo.toString)))))
  case Arm.T2 | Arm.T2F | Arm.F | Arm.P | Arm.H => obj("mcpServers" -> obj())

def agentsJson(workerBase: String, repo: os.Path, skillDir: os.Path, effort: Option[String] = None, index: String = ""): String =
  val extra = s"\n\nRun setup for this benchmark: the default REPL session for this repo is already started and initialized; use `continue` with `--require refs`. scala_repl_add is at ${replAddOf(skillDir)}. Call scala_repl_add by its absolute path, exactly as given, with no environment-variable prefix, no cd and no wrapper: the bridge selects the project from the working directory, which is $repo." +
    // typed arm QI: the query index is part of the definition, so the worker skips status/help
    (if index.isEmpty then "" else s"\n\nThe REPL session is already running and initialized: do not call status or help unless a query fails; generation is optional (omit --generation). These typed queries are preloaded, use them before anything else:\n$index")
  val fields = Vector[(String, ujson.Value)](
    "description" -> "Read-only data worker over this project via the warm Scala REPL (scala_repl_add). Use for every lookup.",
    "prompt" -> (workerBase + extra), "tools" -> strs(Vector("Bash", "Read")), "model" -> "haiku") ++
    effort.map(e => "effort" -> (ujson.Str(e): ujson.Value)).toVector // typed-footprint H4: the agent definition's reasoning effort (probe: max raised worker output 4.5x)
  ujson.write(obj("investigator" -> ujson.Obj.from(fields)))

def claudeArgs(cfg: Cfg, prompt: String, mcpFile: os.Path, agents: Option[String], resumeId: Option[String], budget: Double, system: Option[String] = None): Vector[String] =
  Vector("claude", "-p", prompt, "--model", cfg.model, "--effort", "medium", "--setting-sources", "project", "--strict-mcp-config",
    "--mcp-config", mcpFile.toString, "--output-format", "stream-json", "--verbose", "--max-budget-usd", f"$budget%.4f") ++
    ("--disallowedTools" +: disallowed(cfg.arm, cfg.phase, cfg.noWorker)) ++
    ("--allowedTools" +: allowed(cfg.arm, cfg.phase, cfg.skillDir, cfg.noWorker)) ++
    system.toVector.flatMap(x => Vector("--append-system-prompt", x)) ++
    agents.toVector.flatMap(a => Vector("--agents", a)) ++
    resumeId.toVector.flatMap(id => Vector("--resume", id))

def shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

// child environment: drop variables whose NAME mentions orca (any case) and CLAUDE_CODE_PLUGIN_DIRS; drop Orca.app PATH entries
def cleanEnv(env: Map[String, String]): (Map[String, String], Vector[String], Vector[String]) =
  val dropKeys = env.keys.filter(k => k.toLowerCase.contains("orca") || k == "CLAUDE_CODE_PLUGIN_DIRS").toVector.sorted
  val pathParts = env.get("PATH").map(_.split(':').toVector).getOrElse(Vector.empty)
  val (badPath, goodPath) = pathParts.partition(_.contains("Orca.app"))
  val kept = env -- dropKeys
  (if env.contains("PATH") then kept.updated("PATH", goodPath.mkString(":")) else kept, dropKeys, badPath)

def slugOf(p: os.Path): String = p.toString.map(c => if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') then c else '-')

// ---- stream + transcript parsing (pure) ------------------------------------------------------------
def streamEvents(text: String): Vector[ujson.Value] = text.linesIterator.flatMap(parseJson).toVector
def initSession(evs: Vector[ujson.Value]): Option[String] =
  evs.find(e => e.getStr("type").contains("system") && e.getStr("subtype").contains("init")).flatMap(_.getStr("session_id"))
def resultEvent(evs: Vector[ujson.Value]): Option[ujson.Value] = evs.findLast(_.getStr("type").contains("result"))
// a SendMessage reply arrives after the first result: claude -p runs another turn and emits another result event. The answer is in the last result that carries a json block.
def reconText(evs: Vector[ujson.Value]): String =
  val texts = evs.filter(_.getStr("type").contains("result")).flatMap(_.getStr("result"))
  texts.findLast(t => FenceRe.findFirstIn(t).isDefined).orElse(texts.lastOption).getOrElse("")

final case class Tool(id: String, name: String, input: ujson.Value)
final case class Msg(id: String, model: String, role: String, in: Long, c5: Long, c1: Long, read: Long, out: Long, tools: Vector[Tool], thread: String = ""):
  def prompt: Long = in + c5 + c1 + read

def numL(v: Option[ujson.Value]): Long = v.flatMap(_.numOpt).map(_.toLong).getOrElse(0L)

def msgFrom(j: ujson.Value, role: String, exclude: Set[String]): Option[Msg] =
  for
    _ <- Option.when(j.getStr("type").contains("assistant") && !j.getStr("uuid").exists(exclude))(())
    m <- j.get("message")
    id <- m.getStr("id")
    model = m.getStr("model").getOrElse("?")
    _ <- Option.when(model != "<synthetic>")(())
  yield
    val u = m.get("usage")
    val cc = u.flatMap(_.get("cache_creation"))
    val c5 = cc.flatMap(_.get("ephemeral_5m_input_tokens")).map(x => numL(Some(x)))
    val c1 = cc.flatMap(_.get("ephemeral_1h_input_tokens")).map(x => numL(Some(x)))
    val total = numL(u.flatMap(_.get("cache_creation_input_tokens")))
    val (w5, w1) = if c5.isDefined || c1.isDefined then (c5.getOrElse(0L), c1.getOrElse(0L)) else (total, 0L)
    val tools = m.get("content").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty).flatMap { b =>
      if b.getStr("type").contains("tool_use") then Some(Tool(b.getStr("id").getOrElse(""), b.getStr("name").getOrElse("?"), b.get("input").getOrElse(ujson.Null)))
      else None
    }
    Msg(id, model, role, numL(u.flatMap(_.get("input_tokens"))), w5, w1, numL(u.flatMap(_.get("cache_read_input_tokens"))), numL(u.flatMap(_.get("output_tokens"))), tools)

// a message is written as one line per content block, with repeated usage: merge by message id
def mergeMsgs(acc: Vector[Msg], m: Msg): Vector[Msg] =
  acc.indexWhere(_.id == m.id) match
    case -1 => acc :+ m
    case i =>
      val old = acc(i)
      val base = if m.out >= old.out then m else old
      acc.updated(i, base.copy(tools = (old.tools ++ m.tools).distinctBy(_.id)))

def messagesOf(lines: Vector[String], role: String, exclude: Set[String]): Vector[Msg] =
  lines.flatMap(parseJson).flatMap(msgFrom(_, role, exclude)).foldLeft(Vector.empty[Msg])(mergeMsgs)

final case class Price(in: Double, w5: Double, w1: Double, read: Double, out: Double)
val SonnetPrice = Price(2.0, 2.5, 4.0, 0.10, 10.0)
val HaikuLow = Price(0.10, 0.125, 0.20, 0.01, 0.50)
val HaikuHigh = Price(0.50, 0.625, 1.00, 0.05, 2.50)
def priceFor(m: Msg): (Price, Boolean) =
  if m.model.contains("haiku") then (if m.prompt > 100000 then HaikuHigh else HaikuLow, true)
  else if m.model.contains("sonnet") then (SonnetPrice, true)
  else (SonnetPrice, false)
def costOf(m: Msg): Double =
  val p = priceFor(m)._1
  (m.in * p.in + m.c5 * p.w5 + m.c1 * p.w1 + m.read * p.read + m.out * p.out) / 1e6

def toolCounts(ms: Vector[Msg]): Map[String, Double] =
  ms.flatMap(_.tools.map(_.name)).groupBy(identity).view.mapValues(_.size.toDouble).toMap

def isReplCall(t: Tool): Boolean = t.name == "Bash" && t.input.getStr("command").exists(_.contains("scala_repl_add"))

def modelBucket(model: String): String =
  if model.contains("sonnet") then "sonnet" else if model.contains("haiku") then "haiku" else "other"

// ---- scoring: recon (pure) -------------------------------------------------------------------------
final case class QScore(id: String, pass: Boolean, detail: String, unsupported: Int):
  def json: ujson.Value = obj("pass" -> pass, "detail" -> detail, "unsupported" -> unsupported)

final case class Loc(path: String, line: Int)
val LocRe = """([\w./\-]+\.scala):(\d+)""".r
def locsOf(v: ujson.Value): Vector[Loc] =
  LocRe.findAllMatchIn(ujson.write(v)).map(m => Loc(m.group(1).stripPrefix("./"), m.group(2).toInt)).toVector.distinct
def locEq(a: Loc, b: Loc): Boolean = a.line == b.line && (a.path.endsWith(b.path) || b.path.endsWith(a.path))
def ws(s: String): String = s.trim.replaceAll("\\s+", " ")
def strList(v: ujson.Value): Vector[String] = v.arrOpt.map(_.toVector.flatMap(_.strOpt)).getOrElse(Vector.empty)
def listOf(xs: Iterable[String]): String = xs.toVector.sorted.mkString("[", "; ", "]")
def setDiff(label: String, gold: Set[String], ans: Set[String]): String =
  s"$label missing=${listOf(gold -- ans)} extra=${listOf(ans -- gold)}"

def normSig(s: String): String = ws(s).stripSuffix("=").trim.stripPrefix("def ").trim
def noneish(s: String): Boolean = { val l = s.trim.toLowerCase; l.isEmpty || l.startsWith("none") || l.startsWith("no ") }
def claimedCallers(v: ujson.Value): Option[Int] = v match
  case ujson.Arr(xs) => Some(xs.count(_.strOpt.forall(s => !noneish(s))))
  case ujson.Str(s) => Some(if noneish(s) then 0 else 1)
  case o: ujson.Obj => Vector("nonTestCallers", "callers", "nonTest").flatMap(o.get).headOption.flatMap(claimedCallers)
  case _ => None
def counts(v: ujson.Value): Map[String, Int] =
  v.objOpt.map(_.toMap.flatMap((k, x) => x.numOpt.map(_.toInt).orElse(x.strOpt.flatMap(_.trim.toIntOption)).map(ws(k) -> _))).getOrElse(Map.empty)

// generic scorers for the sets whose questions carry a kind (docs set DOC): record, records, pathset
val LocStrRe = """^(.+?):(\d+)$""".r
def normStr(s: String): String = ws(s.replace("`", "")).toLowerCase.stripPrefix("./")
def scalarEq(g: ujson.Value, a: ujson.Value): Boolean = (g, a) match
  case (ujson.Bool(x), ujson.Bool(y)) => x == y
  case (ujson.Bool(x), ujson.Str(y)) => y.trim.toLowerCase == x.toString
  case (ujson.Num(x), ujson.Num(y)) => x == y
  case (ujson.Num(x), ujson.Str(y)) => y.trim.toDoubleOption.contains(x)
  case (ujson.Str(x), ujson.Num(y)) => x.trim.toDoubleOption.contains(y)
  case (ujson.Str(x), ujson.Str(y)) =>
    (x, y) match
      case (LocStrRe(gp, gl), LocStrRe(ap, al)) => gl == al && (normStr(ap).endsWith(normStr(gp)) || normStr(gp).endsWith(normStr(ap)))
      case _ => normStr(x) == normStr(y)
  case _ => false
def recordMiss(g: ujson.Value, a: ujson.Value): Vector[String] =
  g.objOpt.fold(Vector("gold is not an object"))(_.toVector.flatMap((k, gv) => a.get(k) match
    case Some(av) if scalarEq(gv, av) => None
    case Some(av) => Some(s"${k}: want ${ujson.write(gv)} got ${ujson.write(av)}")
    case None => Some(s"${k}: missing")))
def pathSetScore(q: Question, a: ujson.Value): QScore =
  val g = strList(q.gold).map(_.stripPrefix("./")).toSet
  val x = strList(a).map(_.stripPrefix("./")).toSet
  def hit(p: String, gp: String) = p == gp || p.endsWith("/" + gp)
  val tp = x.count(p => g.exists(hit(p, _)))
  val recall = if g.isEmpty then 1.0 else g.count(gp => x.exists(hit(_, gp))).toDouble / g.size
  val precision = if x.isEmpty then 0.0 else tp.toDouble / x.size
  QScore(q.id, precision >= 0.9 && recall >= 0.9, f"precision=$precision%.2f recall=$recall%.2f answers=${x.size} gold=${g.size}", x.size - tp)
def scoreGeneric(q: Question, a: ujson.Value): QScore = q.kind match
  case "record" =>
    val miss = recordMiss(q.gold, a)
    QScore(q.id, miss.isEmpty, if miss.isEmpty then "record matches" else miss.mkString("; "), 0)
  case "records" =>
    val g = q.gold.arrOpt.map(_.toVector).getOrElse(Vector.empty)
    val x = a.arrOpt.map(_.toVector).getOrElse(Vector.empty)
    val miss = if g.size != x.size then Vector(s"size want ${g.size} got ${x.size}") else g.zip(x).zipWithIndex.flatMap((p, i) => recordMiss(p._1, p._2).map(m => s"[$i] $m"))
    QScore(q.id, miss.isEmpty, if miss.isEmpty then s"${g.size} records match in order" else miss.mkString("; "), 0)
  case "pathset" => pathSetScore(q, a)
  case other => QScore(q.id, false, s"no generic scorer for kind $other", 0)

def scoreOne(q: Question, ans: Option[ujson.Value]): QScore = ans match
  case None => QScore(q.id, false, "no answer", 0)
  case Some(a) if q.kind.nonEmpty => scoreGeneric(q, a)
  case Some(a) => q.id match
    case "Q1" =>
      val g = strList(q.gold).map(normSig).toSet; val x = strList(a).map(normSig).toSet
      QScore(q.id, g == x, setDiff("sigs", g, x), 0)
    case "Q2" =>
      def nm(s: String) = s.trim.replace("`", "").split('.').last
      val g = strList(q.gold).map(nm).toSet; val x = strList(a).map(nm).toSet
      QScore(q.id, g == x, setDiff("cases", g, x), 0)
    case "Q3" =>
      val gAt = q.gold.get("at").toVector.flatMap(locsOf)
      val xAt = a.get("at").toVector.flatMap(locsOf)
      val atOk = gAt.nonEmpty && gAt.forall(g => xAt.exists(locEq(_, g)))
      val gF = q.gold.get("fields").map(strList).getOrElse(Vector.empty).map(ws).toSet
      val xF = a.get("fields").map(strList).getOrElse(Vector.empty).map(ws).toSet
      QScore(q.id, atOk && gF == xF, s"at=$atOk ${setDiff("fields", gF, xF)}", 0)
    case "Q5" =>
      // hops with "optional": true are accepted but neither required nor counted as unsupported
      val hops = q.gold.arrOpt.map(_.toVector).getOrElse(Vector.empty)
      def locsAt(h: ujson.Value) = h.get("at").toVector.flatMap(locsOf)
      val required = hops.filterNot(_.get("optional").exists(_.boolOpt.contains(true))).flatMap(locsAt)
      val optional = hops.filter(_.get("optional").exists(_.boolOpt.contains(true))).flatMap(locsAt)
      val x = locsOf(a)
      val missed = required.filterNot(gl => x.exists(locEq(_, gl)))
      val extra = x.filterNot(xl => (required ++ optional).exists(locEq(_, xl)))
      val optHit = optional.count(ol => x.exists(locEq(_, ol)))
      QScore(q.id, missed.isEmpty, s"required=${required.size - missed.size}/${required.size} missed=${listOf(missed.map(l => s"${l.path}:${l.line}"))} optionalHit=${optHit}/${optional.size} extra=${extra.size} (extras are unsupported claims, not a fail)", extra.size)
    case "Q4" =>
      val g = q.gold.arrOpt.map(_.toVector).getOrElse(Vector.empty).flatMap(_.get("at")).flatMap(locsOf)
      val x = locsOf(a)
      val missing = g.filterNot(gl => x.exists(locEq(_, gl)))
      val extra = x.filterNot(xl => g.exists(locEq(_, xl)))
      QScore(q.id, missing.isEmpty && extra.isEmpty, s"missing=${missing.size} extra=${listOf(extra.map(l => s"${l.path}:${l.line}"))}", extra.size)
    case "Q6" =>
      claimedCallers(a) match
        case Some(n) => QScore(q.id, n == 0, s"named non-test callers=$n", n)
        case None => QScore(q.id, false, "unreadable Q6 answer", 0)
    case "Q7" =>
      val x = counts(a)
      val golds = Vector("type-only" -> counts(q.gold)) ++ q.alt.map(v => "type+companion" -> counts(v))
      def diffs(g: Map[String, Int]) = (g.keySet ++ x.keySet).toVector.filter(k => g.get(k) != x.get(k))
      golds.find((_, g) => g == x && x.nonEmpty) match
        case Some((name, _)) => QScore(q.id, true, s"matched gold=$name", 0)
        case None => QScore(q.id, false, "matched gold=none; " + golds.map((n, g) => s"$n: ${diffs(g).size} differing keys").mkString("; "), 0)
    case "Q8" => pathSetScore(q, a)
    case other => QScore(other, false, "no scorer", 0)

val FenceRe = """(?s)```json\s*(.*?)```""".r
def scoreRecon(phase: Phase, qs: Vector[Question], finalText: String): ujson.Value =
  val blocks = FenceRe.findAllMatchIn(finalText).map(_.group(1)).toVector
  val answers = blocks.lastOption.flatMap(parseJson)
  val scores = selectedQuestions(phase, qs).map(q => scoreOne(q, answers.flatMap(_.get(q.id))))
  obj("blocks" -> blocks.size, "formatOk" -> (blocks.size == 1 && answers.isDefined), "passed" -> scores.count(_.pass), "of" -> scores.size,
    "unsupportedClaims" -> scores.map(_.unsupported).sum,
    "perQuestion" -> ujson.Obj.from(scores.map(s => s.id -> s.json)))

def fakeReconText(phase: Phase, qs: Vector[Question]): String =
  val a = ujson.Obj.from(selectedQuestions(phase, qs).map(q => q.id -> (if q.id == "Q6" then q.gold.get("nonTestCallers").getOrElse(ujson.Arr()) else q.gold)))
  "```json\n" + ujson.write(a, indent = 2) + "\n```"

// ---- boundary: processes and files -----------------------------------------------------------------
def shRaw(cmd: Seq[String], cwd: os.Path, env: Map[String, String] = Map.empty, timeoutMs: Long = 600000L, merge: Boolean = true): R[(Int, String)] =
  Try(os.proc(cmd).call(cwd = cwd, env = env, check = false, mergeErrIntoOut = merge, stderr = if merge then os.Pipe else os.Inherit, timeout = timeoutMs))
    .toEither.left.map(e => s"${cmd.take(3).mkString(" ")}: ${e.getMessage}").map(r => (r.exitCode, r.out.text()))

def sh(cmd: Seq[String], cwd: os.Path, env: Map[String, String] = Map.empty, timeoutMs: Long = 600000L, merge: Boolean = true): R[String] =
  shRaw(cmd, cwd, env, timeoutMs, merge).flatMap((c, o) => if c == 0 then Right(o) else Left(s"${cmd.take(3).mkString(" ")} exit $c: ${o.takeRight(1500)}"))

def timed[A](f: => A): (A, Double) =
  val t = System.nanoTime()
  val a = f
  (a, (System.nanoTime() - t) / 1e9)

def attempt[A](what: String)(f: => A): R[A] = Try(f).toEither.left.map(e => s"$what: ${e.getMessage}")

def goldFileOf(set: String): os.Path = if set == "A" then GoldFile else BenchDir / s"recon-$set-$StartCommit.json"
def loadQuestions(set: String = "A"): R[Vector[Question]] =
  attempt("gold")(ujson.read(os.read(goldFileOf(set)))).map(_("questions").arr.toVector.map(q => Question(q("id").str, q("q").str, q("gold"), q.get("altGold"), q.getStr("kind").getOrElse(""), q.getStr("hint").getOrElse(""))))

def ledgerEntries: Vector[ujson.Value] =
  if os.exists(LedgerFile) then os.read.lines(LedgerFile).toVector.flatMap(parseJson) else Vector.empty
def spent: Double = ledgerEntries.flatMap(_.getNum("costUSD")).sum

def gate(cap: Double): R[Unit] =
  val s = spent
  if s + cap > Ceiling then Left(f"STOP: budget gate: spent $$$s%.4f + cap $$$cap%.2f > ceiling $$$Ceiling%.2f") else Right(())

final case class Quota(utilization: Double, resetsAt: Long)
def quotaOf(streamText: String): Option[Quota] =
  streamEvents(streamText).findLast(_.getStr("type").contains("rate_limit_event")).flatMap { e =>
    for
      w <- e.get("rate_limit_info").flatMap(_.get("unifiedWindows")).flatMap(_.get("five_hour"))
      u <- w.getNum("utilization")
    yield Quota(u, w.getNum("resetsAt").map(_.toLong).getOrElse(0L))
  }
// latest five-hour window reading from the newest stream.jsonl (under the work dir) that carries one; expired windows are ignored
def latestQuota(work: os.Path): Option[Quota] =
  if !os.exists(work) then None
  else os.list(work).filter(os.isDir).map(_ / "stream.jsonl").filter(os.exists).sortBy(f => -os.mtime(f)).iterator
    .flatMap(f => Try(os.read(f)).toOption.flatMap(quotaOf)).nextOption().filter(_.resetsAt > System.currentTimeMillis() / 1000)
def quotaGuard(cfg: Cfg): R[Option[Double]] =
  val q = latestQuota(cfg.work)
  q match
    case Some(x) if x.utilization >= QuotaLimit && !cfg.dryRun => Left(f"STOP: quota guard: five-hour utilization ${x.utilization}%.2f >= $QuotaLimit%.2f (window resets at epoch ${x.resetsAt})")
    case _ => Right(q.map(_.utilization))

def cmdLedger: R[String] =
  val es = ledgerEntries
  val lines = es.map(e => f"${e.getStr("runId").getOrElse("?")}%-28s ${e.getNum("costUSD").getOrElse(0.0)}%8.4f")
  Right((s"runs: ${es.size}" +: lines :+ f"spent: $$${spent}%.4f of $$$Ceiling%.2f").mkString("\n"))

def ensure(p: os.Path): R[os.Path] = if os.exists(p) then Right(p) else Left(s"missing: $p")

def exportAndPrepare(runDir: os.Path): R[(os.Path, Double)] =
  val repo = runDir / "repo"
  for
    _ <- attempt("mkdir")(os.makeDir.all(repo))
    _ <- sh(Seq("git", "-C", TargetRepo.toString, "archive", "--format=tar", "-o", (runDir / "src.tar").toString, StartCommit), runDir)
    _ <- sh(Seq("tar", "-xf", (runDir / "src.tar").toString, "-C", repo.toString), runDir)
    prep = timed(sh(PrepareCommand, repo, timeoutMs = 1800000L))
    _ <- prep._1.left.map(e => s"prepare failed: $e")
  yield (repo, prep._2)

def replEnv(repo: os.Path): Map[String, String] = Map("SCALA_REPL_ROOT" -> repo.toString)

def warmRepl(repo: os.Path, skillDir: os.Path): R[Double] =
  val replAdd = replAddOf(skillDir)
  val (r, secs) = timed(for
    _ <- sh(Seq(replAdd.toString, "start"), repo, replEnv(repo), 600000L)
    st <- sh(Seq(replAdd.toString, "status"), repo, replEnv(repo), 120000L, merge = false)
    gen <- Try(ujson.read(st.trim.linesIterator.toVector.last)("generation").str).toEither.left.map(e => s"status parse: $e: $st")
    _ <- sh(Seq(replAdd.toString, "init", "--generation", gen, "--publish", "refs", "--", "val refs = semanticIndex.symbols.size"), repo, replEnv(repo), 600000L)
  yield ())
  r.map(_ => secs)

def stopRepl(repo: os.Path, skillDir: os.Path): R[Unit] = sh(Seq(replAddOf(skillDir).toString, "stop"), repo, replEnv(repo), 120000L).map(_ => ())

def copyTranscripts(repo: os.Path, sid: String, runDir: os.Path): R[Unit] =
  val src = os.home / ".claude" / "projects" / slugOf(repo)
  attempt("copy transcripts") {
    val main = src / s"$sid.jsonl"
    if os.exists(main) then os.copy(main, runDir / "transcripts" / s"$sid.jsonl", createFolders = true)
    if os.isDir(src / sid) then os.copy(src / sid, runDir / "transcripts" / sid, createFolders = true, mergeFolders = true)
  }

def jsonlFiles(dir: os.Path): Vector[os.Path] =
  if !os.exists(dir) then Vector.empty else os.walk(dir).filter(p => os.isFile(p) && p.ext == "jsonl").sortBy(_.toString).toVector

def transcriptsOf(runDir: os.Path, exclude: Set[String]): Vector[Msg] =
  val dir = runDir / "transcripts"
  jsonlFiles(dir).flatMap(f => messagesOf(os.read.lines(f).toVector, if f.relativeTo(dir).segments.size == 1 then "parent" else "worker", exclude).map(_.copy(thread = f.relativeTo(dir).toString)))

def uuidsOf(runDir: os.Path): Set[String] =
  jsonlFiles(runDir / "transcripts").flatMap(os.read.lines(_)).flatMap(parseJson).flatMap(_.getStr("uuid")).toSet

// ---- hidden specs (task1) --------------------------------------------------------------------------
def testCounts(out: String): ujson.Value =
  val ms = """(\d+) failed, (\d+) ignored, (\d+) total""".r.findAllMatchIn(out).toVector
  obj("failed" -> ms.map(_.group(1).toInt).sum, "ignored" -> ms.map(_.group(2).toInt).sum, "total" -> ms.map(_.group(3).toInt).sum,
    "failingTests" -> strs(out.linesIterator.map(_.trim).filter(_.startsWith("==> X")).take(50).toVector))

def hiddenSpecs(repo: os.Path, runDir: os.Path, dry: Boolean): R[ujson.Value] =
  val copyCmds = SpecFiles.map(f => s"git -C $TargetRepo show $ImplCommit:$f > $repo/$f")
  val runCmds = HiddenCommands.map(_.mkString(" "))
  if dry then Right(obj("skipped" -> true, "wouldCopy" -> strs(copyCmds), "wouldRun" -> strs(runCmds)))
  else
    for
      _ <- SpecFiles.foldLeft[R[Unit]](Right(())) { (acc, f) =>
        acc.flatMap(_ => sh(Seq("git", "-C", TargetRepo.toString, "show", s"$ImplCommit:$f"), TargetRepo, merge = false)
          .flatMap(t => attempt(s"write $f")(os.write.over(repo / os.RelPath(f), t, createFolders = true))))
      }
    yield
      val results = HiddenCommands.zipWithIndex.map { (c, i) =>
        shRaw(c, repo, timeoutMs = 1800000L) match
          case Left(e) => obj("cmd" -> c.mkString(" "), "error" -> e)
          case Right((code, out)) =>
            os.write.over(runDir / s"hidden-$i.txt", out)
            obj("cmd" -> c.mkString(" "), "exit" -> code, "pass" -> (code == 0), "counts" -> testCounts(out), "output" -> s"hidden-$i.txt")
      }
      obj("skipped" -> false, "results" -> arr(results))

// ---- hidden specs (task123) ------------------------------------------------------------------------
// The plan's tasks 1 to 4 were ONE squashed implementation commit (ImplCommit), so the specs of tasks 2 and 3 come from the same commit; there is no per-task commit.
// Specs are applied per task and cumulatively (task 1 specs, run, then task 2 specs added, run, ...), so a task passes on its own specs without needing the later ones.
// Ripple files (HostLaws, HeadlessHostSuite, HostedSuite, WsHost*Suite, ViewSuite) are not copied: the model must update those constructions itself; ViewSuite also holds task 4 tests.
// A final __.test run covers them all.
final case class HiddenTask(n: Int, specs: Vector[String], commands: Vector[Vector[String]])
def millTest(m: String): Vector[String] = Vector("mill", "--no-daemon", m)
val HiddenTasks = Vector(
  HiddenTask(1, SpecFiles, Vector(millTest("domain.code.common.test"), millTest("ui.common.test"))),
  HiddenTask(2, Vector(
    "ui/common/test/src/graphx/ui/common/RetextCanvasSuite.scala",
    "ui/common/test/src/graphx/ui/common/RetextsSuite.scala",
    "ui/common/test/src/graphx/ui/common/SceneDiffSuite.scala",
    "ui/arhitecture/test/src/graphx/ui/arhitecture/UiWorldLaws.scala",
    "ui/arhitecture/test/src/graphx/ui/arhitecture/WorldGens.scala",
    "ui/details/graph/test/src/graphx/ui/details/graph/DiveSuite.scala"),
    Vector(millTest("ui.common.test"), millTest("ui.arhitecture.test"), millTest("ui.details.graph.test"))),
  HiddenTask(3, Vector(
    "viewer/details/ws/test/src/graphx/viewer/details/ws/InlineComposeSuite.scala",
    "viewer/details/ws/test/src/graphx/viewer/details/ws/SceneDrawSuite.scala",
    "viewer/details/ws/test/src/graphx/viewer/details/ws/SessionSuite.scala",
    "viewer/common/test/src/graphx/viewer/common/CodecsSuite.scala",
    "viewer/common/test/src/graphx/viewer/common/DrawDiffSuite.scala"),
    Vector(millTest("viewer.details.ws.test"), millTest("viewer.common.test"))))
val HiddenFinal = millTest("__.test")

def writeSpecs(repo: os.Path, specs: Vector[String]): R[Unit] =
  specs.foldLeft[R[Unit]](Right(())) { (acc, f) =>
    acc.flatMap(_ => sh(Seq("git", "-C", TargetRepo.toString, "show", s"$ImplCommit:$f"), TargetRepo, merge = false)
      .flatMap(t => attempt(s"write $f")(os.write.over(repo / os.RelPath(f), t, createFolders = true))))
  }

// a Bash mill of the model (ED-old) leaves a daemon holding the repo's out lock (its command line does not name the repo, so pkill -f cannot find it); `mill shutdown` stops it. Best effort.
def stopMill(repo: os.Path): Unit =
  val _ = shRaw(Seq("mill", "shutdown"), repo, timeoutMs = 120000L)

def runHidden(c: Vector[String], repo: os.Path, runDir: os.Path, task: Int, tag: String): ujson.Value =
  shRaw(c, repo, timeoutMs = 1800000L) match
    case Left(e) => obj("task" -> task, "cmd" -> c.mkString(" "), "error" -> e, "pass" -> false)
    case Right((code, out)) =>
      os.write.over(runDir / s"hidden-$tag.txt", out)
      obj("task" -> task, "cmd" -> c.mkString(" "), "exit" -> code, "pass" -> (code == 0), "counts" -> testCounts(out), "output" -> s"hidden-$tag.txt")

def hiddenTasks(repo: os.Path, runDir: os.Path, dry: Boolean): R[ujson.Value] =
  val copyCmds = HiddenTasks.flatMap(t => t.specs.map(f => s"task ${t.n}: git -C $TargetRepo show $ImplCommit:$f > $repo/$f"))
  val runCmds = HiddenTasks.flatMap(t => t.commands.map(c => s"task ${t.n}: ${c.mkString(" ")}")) :+ s"all: ${HiddenFinal.mkString(" ")}"
  if dry then Right(obj("skipped" -> true, "wouldCopy" -> strs(copyCmds), "wouldRun" -> strs(runCmds)))
  else
    stopMill(repo)
    HiddenTasks.foldLeft[R[Vector[ujson.Value]]](Right(Vector.empty)) { (acc, t) =>
      for
        rs <- acc
        _ <- writeSpecs(repo, t.specs)
      yield rs ++ t.commands.zipWithIndex.map((c, i) => runHidden(c, repo, runDir, t.n, s"t${t.n}-$i"))
    }.map { perCommand =>
      val all = runHidden(HiddenFinal, repo, runDir, 0, "all")
      val perTask = HiddenTasks.map(t => obj("task" -> t.n, "pass" -> perCommand.filter(_.getNum("task").contains(t.n.toDouble)).forall(_.get("pass").flatMap(_.boolOpt).contains(true))))
      obj("skipped" -> false, "results" -> arr(perCommand :+ all), "perTask" -> arr(perTask))
    }

// ---- scoring a run ---------------------------------------------------------------------------------
def metaJson(m: Meta): ujson.Value = obj("runId" -> m.runId, "arm" -> m.cfg.arm.toString, "phase" -> m.cfg.phase.tag, "rep" -> m.cfg.rep,
  "work" -> m.cfg.work.toString, "capUsd" -> m.cfg.capUsd, "model" -> m.cfg.model, "dryRun" -> m.cfg.dryRun,
  "resumeFrom" -> m.cfg.resumeFrom.fold(ujson.Null: ujson.Value)(p => ujson.Str(p.toString)), "repo" -> m.repo.toString, "sessionId" -> m.sessionId,
  "wallSeconds" -> m.wallSeconds, "prepSeconds" -> m.prepSeconds, "warmSeconds" -> m.warmSeconds, "claudeExit" -> m.claudeExit,
  "skillDir" -> m.cfg.skillDir.toString, "qset" -> m.cfg.qset, "chainId" -> m.cfg.chainId, "pos" -> m.cfg.pos, "isLast" -> m.cfg.isLast, "startedAt" -> m.startedAt, "removedEnv" -> strs(m.removedEnv), "removedPath" -> strs(m.removedPath),
  "quotaBefore" -> m.quotaBefore.fold(ujson.Null: ujson.Value)(num),
  "steer" -> m.cfg.steer, "workerEffort" -> m.cfg.workerEffort.fold(ujson.Null: ujson.Value)(ujson.Str(_)), "variant" -> m.cfg.variant)

def readMeta(runDir: os.Path): R[Meta] =
  for
    j <- attempt("run.json")(ujson.read(os.read(runDir / "run.json")))
    arm <- Try(Arm.valueOf(j("arm").str)).toEither.left.map(_.getMessage)
    phase <- Phase.values.find(_.tag == j("phase").str).toRight("bad phase")
  yield
    val cfg = Cfg(arm, phase, j("rep").num.toInt, os.Path(j("work").str), j("capUsd").num, j("model").str, j("dryRun").bool, j.get("resumeFrom").flatMap(_.strOpt).map(os.Path(_)), j.get("skillDir").flatMap(_.strOpt).map(os.Path(_)).getOrElse(SkillDir),
      j.get("qset").flatMap(_.strOpt).getOrElse("A"), j.get("chainId").flatMap(_.strOpt).getOrElse(""), j.get("pos").flatMap(_.numOpt).map(_.toInt).getOrElse(1), j.get("isLast").flatMap(_.boolOpt).getOrElse(true),
      j.get("steer").flatMap(_.boolOpt).getOrElse(false), j.get("workerEffort").flatMap(_.strOpt), j.get("variant").flatMap(_.strOpt).getOrElse(""))
    Meta(j("runId").str, cfg, os.Path(j("repo").str), j("sessionId").str, j("wallSeconds").num, j("prepSeconds").num, j("warmSeconds").num,
      j("claudeExit").num.toInt, j("startedAt").str, strList(j("removedEnv")), strList(j("removedPath")), j.get("quotaBefore").flatMap(_.numOpt))

// ---- skill directory identity and worker REPL evaluations (T2/T2F) --------------------------------
def skillInfo(dir: os.Path): ujson.Value =
  val files = if os.isDir(dir) then os.list(dir).filter(p => os.isFile(p) && p.ext == "scala").sortBy(_.last).toVector else Vector.empty
  val md = java.security.MessageDigest.getInstance("SHA-256")
  files.foreach { f =>
    md.update(f.last.getBytes("UTF-8"))
    md.update(0.toByte)
    md.update(os.read.bytes(f))
  }
  obj("dir" -> dir.toString, "scalaHash" -> md.digest().map(b => f"${b & 0xff}%02x").mkString.take(16), "files" -> strs(files.map(_.last)), "hasDescribe" -> files.exists(_.last == "describe.scala"))

final case class Eval(thread: String, code: String, failed: Boolean, text: String)
val EvalRe = """(?s).*scala_repl_add['"]?\s+(?:init|continue)\b.*""".r
val DescribeRe = """\bdescribe(?:Ext|Givens|Sym)?\s*[\(\[]""".r
val HintStartRe = """^(?:members of |extension methods of |names near |.* has no .*→|.* is (?:a Map|a Seq|a Set|a value), not a method)""".r

def resultText(b: ujson.Value): String = b.get("content") match
  case Some(ujson.Str(s)) => s
  case Some(ujson.Arr(xs)) => xs.toVector.flatMap(_.getStr("text")).mkString("\n")
  case _ => ""

// Bash calls of scala_repl_add init/continue in one transcript, in order, paired with their tool_result
def evalsOf(lines: Vector[String], thread: String): Vector[Eval] =
  val blocks = lines.flatMap(parseJson).flatMap(j =>
    j.get("message").flatMap(_.get("content")).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty).map(b => (j.getStr("type").getOrElse(""), b)))
  val uses = blocks.collect {
    case ("assistant", b) if b.getStr("type").contains("tool_use") && b.getStr("name").contains("Bash") =>
      (b.getStr("id").getOrElse(""), b.get("input").flatMap(_.getStr("command")).getOrElse(""))
  }.filter((_, c) => EvalRe.matches(c)).distinctBy(_._1)
  val results = blocks.collect {
    case ("user", b) if b.getStr("type").contains("tool_result") =>
      b.getStr("tool_use_id").getOrElse("") -> (b.get("is_error").flatMap(_.boolOpt).getOrElse(false), resultText(b))
  }.toMap
  uses.map((id, c) => results.get(id).fold(Eval(thread, c, false, ""))((err, txt) => Eval(thread, c, err, txt)))

def failureKind(text: String): String =
  if text.contains("is not a member of") then "notAMember" else if text.contains("Not found:") then "notFound" else "other"

// lines the bridge appended as a hint: from the first hint header up to the generation line
def hintLines(text: String): Int =
  val ls = text.linesIterator.toVector
  ls.indexWhere(l => HintStartRe.findFirstIn(l).isDefined) match
    case -1 => 0
    case i => ls.drop(i).takeWhile(l => !l.startsWith("Current generation:")).size

// per failure streak: evaluations from its first failure up to and including the next success (None = never recovered)
def recoverySteps(seq: Vector[Eval]): Vector[Option[Int]] =
  seq.indices.filter(i => seq(i).failed && (i == 0 || !seq(i - 1).failed)).toVector.map { i =>
    val j = seq.indexWhere(!_.failed, i)
    if j < 0 then None else Some(j - i)
  }

def evalStats(dirs: Vector[os.Path]): ujson.Value =
  val es = dirs.flatMap { d =>
    val tdir = d / "transcripts"
    jsonlFiles(tdir).filter(_.relativeTo(tdir).segments.size > 1).flatMap(f => evalsOf(os.read.lines(f).toVector, f.relativeTo(tdir).toString))
  }
  val failed = es.filter(_.failed)
  val kinds = failed.groupBy(e => failureKind(e.text)).view.mapValues(_.size).toMap
  val steps = es.groupBy(_.thread).values.toVector.flatMap(recoverySteps)
  val recovered = steps.flatten
  obj("total" -> es.size, "failed" -> failed.size, "failedRate" -> (if es.isEmpty then 0.0 else failed.size.toDouble / es.size),
    "failedNotAMember" -> kinds.getOrElse("notAMember", 0), "failedNotFound" -> kinds.getOrElse("notFound", 0), "failedOther" -> kinds.getOrElse("other", 0),
    "describeEvals" -> es.count(e => DescribeRe.findFirstIn(e.code).isDefined),
    "failedWithHint" -> failed.count(e => hintLines(e.text) > 0), "hintLines" -> failed.map(e => hintLines(e.text)).sum,
    "failureStreaks" -> steps.size, "unrecoveredStreaks" -> steps.count(_.isEmpty), "evalsUntilSuccess" -> recovered.sum,
    "evalsUntilSuccessMean" -> (if recovered.isEmpty then 0.0 else recovered.sum.toDouble / recovered.size))

val SaveRe = "saveHelper\\(\\s*\"([^\"]+)\"".r
// worker REPL evaluations split into those already in the resumed history (uuid in exclude) and those of this phase
// parent = true: the parent's own transcript instead (typed arm D evaluates in the parent)
def evalsSplit(runDir: os.Path, exclude: Set[String], parent: Boolean = false): (Vector[Eval], Vector[Eval]) =
  val tdir = runDir / "transcripts"
  val files = jsonlFiles(tdir).filter(f => (f.relativeTo(tdir).segments.size == 1) == parent)
  def old(l: String): Boolean = parseJson(l).flatMap(_.getStr("uuid")).exists(exclude)
  val all = files.map(f => (f.relativeTo(tdir).toString, os.read.lines(f).toVector))
  (all.flatMap((t, ls) => evalsOf(ls.filter(old), t)), all.flatMap((t, ls) => evalsOf(ls.filterNot(old), t)))

def callsTo(name: String, es: Vector[Eval]): Int =
  val q = java.util.regex.Pattern.quote(name)
  val re = ("\\b" + q + "\\s*[\\(\\[]").r
  es.count { e =>
    val code = e.code.replaceAll("\\bdef\\s+" + q + "\\b", "").replace("saveHelper(\"" + name + "\"", "")
    re.findFirstIn(code).isDefined
  }

def chainMetrics(runDir: os.Path, exclude: Set[String], parent: Vector[Msg], worker: Vector[Msg]): ujson.Value =
  val (hist, now) = evalsSplit(runDir, exclude)
  val before = hist.flatMap(e => SaveRe.findAllMatchIn(e.code).map(_.group(1))).distinct
  val saved = now.flatMap(e => SaveRe.findAllMatchIn(e.code).map(_.group(1))).distinct
  val reuse = before.map(n => n -> callsTo(n, now))
  val samePhase = saved.map(n => n -> callsTo(n, now))
  val ptools = parent.flatMap(_.tools).map(_.name)
  val noteRe = "\\bnote\\(".r
  val notesRe = "\\bnotes\\(".r
  obj("workerRequests" -> worker.size, "parentTurns" -> parent.size, "workerThreadsThisPhase" -> worker.map(_.thread).distinct.size,
    "maxWorkerPrompt" -> num(worker.map(_.prompt).maxOption.getOrElse(0L).toDouble),
    "parentAgentCalls" -> ptools.count(n => n == "Agent" || n == "Task"), "parentSendMessage" -> ptools.count(_ == "SendMessage"), "parentToolSearch" -> ptools.count(_ == "ToolSearch"),
    "evals" -> now.size, "failedEvals" -> now.count(_.failed),
    "saveHelperCalls" -> now.map(e => SaveRe.findAllMatchIn(e.code).size).sum, "savedNames" -> strs(saved),
    "noteCalls" -> now.map(e => noteRe.findAllMatchIn(e.code).size).sum,
    "helpersConsults" -> now.count(_.code.contains("helpers()")), "notesConsults" -> now.count(e => notesRe.findFirstIn(e.code).isDefined),
    "priorHelpers" -> strs(before), "priorHelperCalls" -> numObj(reuse.map((n, c) => n -> c.toDouble).toMap), "priorHelperCallEvals" -> reuse.map(_._2).sum,
    "samePhaseHelperCallEvals" -> samePhase.map(_._2).sum)

// ---- typed-footprint metrics (docs/plans/typed-footprint.md) -------------------------------------------
val BypassBashRe = """(^|[\s;|&(])(grep|rg|cat|sed|head|tail|awk|find|wc)(\s|$)""".r
val QueryRe = """\b(callersOf|callPath|refCounts|testsReferencing|members|enumCases|fields|subtypes|supertypes|whereIs)\s*\(""".r

// md and build/test footprint: REPL evaluation output attributed per helper (an evaluation that calls several helpers counts its whole output under each),
// plus the non-REPL tool results (Bash, Read, Grep) that touch Markdown or run mill, and the number of mill invocations
val HelperRe = """(?<![.\w])(mdOutline|mdSection|mdRecent|mdFind|mdLinksTo|mdFiles|mdDocument|mdHeadings|mdExcerpt|mdFindHeader|mdSearchHeadings|mdLinks|compile|test|testsOf|build|buildResult|sh|shT)\s*\(""".r
val MdHelperNames = Set("mdOutline", "mdSection", "mdRecent", "mdFind", "mdLinksTo", "mdFiles", "mdDocument", "mdHeadings", "mdExcerpt", "mdFindHeader", "mdSearchHeadings", "mdLinks")
val BuildHelperNames = Set("compile", "test", "testsOf", "build", "buildResult")
val MillWordRe = """(^|[\s;|&(/])mill(\s|$)""".r
final case class ToolResult(name: String, input: ujson.Value, text: String)

// every tool call of one transcript paired with its tool_result text
def toolResultsOf(lines: Vector[String]): Vector[ToolResult] =
  val blocks = lines.flatMap(parseJson).flatMap(j =>
    j.get("message").flatMap(_.get("content")).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty).map(b => (j.getStr("type").getOrElse(""), b)))
  val uses = blocks.collect { case ("assistant", b) if b.getStr("type").contains("tool_use") => (b.getStr("id").getOrElse(""), b.getStr("name").getOrElse("?"), b.get("input").getOrElse(ujson.Null)) }.distinctBy(_._1)
  val results = blocks.collect { case ("user", b) if b.getStr("type").contains("tool_result") => b.getStr("tool_use_id").getOrElse("") -> resultText(b) }.toMap
  uses.map((id, n, in) => ToolResult(n, in, results.getOrElse(id, "")))

def mdBuildMetrics(runDir: os.Path, evals: Vector[Eval]): ujson.Value =
  val tdir = runDir / "transcripts"
  val tools = jsonlFiles(tdir).flatMap(f => toolResultsOf(os.read.lines(f).toVector))
  def cmd(t: ToolResult) = t.input.getStr("command").getOrElse("")
  val bash = tools.filter(t => t.name == "Bash" && !EvalRe.matches(cmd(t)))
  val bashMd = bash.filter(t => cmd(t).contains(".md"))
  val readMd = tools.filter(t => (t.name == "Read" && t.input.getStr("file_path").exists(_.endsWith(".md"))) || (t.name == "Grep" && ujson.write(t.input).contains(".md")))
  val bashMill = bash.filter(t => MillWordRe.findFirstIn(cmd(t)).isDefined)
  def helpersOf(e: Eval): Set[String] = HelperRe.findAllMatchIn(e.code).map(_.group(1)).toSet
  val perHelper = evals.flatMap(e => helpersOf(e).toVector.map(h => h -> e.text.length)).groupMapReduce(_._1)(_._2)(_ + _)
  val mdEvals = evals.filter(e => helpersOf(e).exists(MdHelperNames))
  val shMill = evals.filter(e => e.code.contains("\"mill\"") && helpersOf(e).exists(Set("sh", "shT", "build")))
  val buildEvals = (evals.filter(e => helpersOf(e).exists(BuildHelperNames)) ++ shMill).distinct
  val logFile = runDir / "repo" / ".repl-session" / "mill-invocations.log"
  val replMills = if os.exists(logFile) then os.read.lines(logFile).count(_.trim.nonEmpty) else 0
  val readScala = tools.filter(t => t.name == "Read" && t.input.getStr("file_path").exists(_.endsWith(".scala")))
  val bashScala = bash.filter(t => cmd(t).contains(".scala") && MillWordRe.findFirstIn(cmd(t)).isEmpty)
  val editCalls = tools.count(t => t.name == "Edit" || t.name == "Write")
  val verifyEvals = (evals.filter(e => helpersOf(e).exists(Set("compile", "test", "build"))) ++ shMill).distinct
  val mdChars = mdEvals.map(_.text.length).sum + bashMd.map(_.text.length).sum + readMd.map(_.text.length).sum
  val buildChars = buildEvals.map(_.text.length).sum + bashMill.map(_.text.length).sum
  obj("replEvalChars" -> evals.map(_.text.length).sum, "evalCharsByHelper" -> numObj(perHelper.map((k, v) => k -> v.toDouble)),
    "mdEvals" -> mdEvals.size, "mdEvalChars" -> mdEvals.map(_.text.length).sum, "bashMdCalls" -> bashMd.size, "bashMdChars" -> bashMd.map(_.text.length).sum,
    "readMdCalls" -> readMd.size, "readMdChars" -> readMd.map(_.text.length).sum, "mdChars" -> mdChars,
    "buildEvals" -> buildEvals.size, "buildEvalChars" -> buildEvals.map(_.text.length).sum, "bashMillCalls" -> bashMill.size, "bashMillChars" -> bashMill.map(_.text.length).sum,
    "buildChars" -> buildChars, "millInvocations" -> (bashMill.size + replMills + shMill.size),
    "readScalaCalls" -> readScala.size, "readScalaChars" -> readScala.map(_.text.length).sum, "bashScalaCalls" -> bashScala.size, "bashScalaChars" -> bashScala.map(_.text.length).sum,
    "editCalls" -> editCalls, "verifyRuns" -> (bashMill.size + verifyEvals.size))

// per claude session (ED-split: one per plan task, in order; otherwise the single session): parent requests, peak prompt, requests over 100K, recomputed cost
def sessionBreakdown(runDir: os.Path, parent: Vector[Msg]): ujson.Value =
  val ids = sessionStreams(runDir).flatMap(p => initSession(streamEvents(os.read(p))))
  val threads = if ids.nonEmpty then ids.map(id => s"$id.jsonl") else parent.map(_.thread).distinct
  arr(threads.zipWithIndex.map { (th, i) =>
    val ms = parent.filter(_.thread == th)
    obj("session" -> (i + 1), "requests" -> ms.size, "maxContext" -> num(ms.map(_.prompt).maxOption.getOrElse(0L).toDouble), "requestsOver100K" -> ms.count(_.prompt > 100000),
      "promptTokensOver100K" -> num(ms.map(_.prompt).filter(_ > 100000).sum.toDouble), "costRecomputedUSD" -> ms.map(costOf).sum)
  })

// worker-side footprint of one phase: tokens, requests, text-tool bypasses of the REPL, steering denials, REPL evaluations
def typedMetrics(runDir: os.Path, evs: Vector[ujson.Value], worker: Vector[Msg], workerNow: Vector[Eval], parent: Vector[Msg], parentNow: Vector[Eval]): ujson.Value =
  val now = workerNow ++ parentNow // D: the parent's evaluations are the only ones; other arms: the worker's
  val tools = worker.flatMap(_.tools)
  val bash = tools.filter(_.name == "Bash").flatMap(_.input.getStr("command"))
  val reads = tools.filter(_.name == "Read").flatMap(_.input.getStr("file_path"))
  val thinking = evs.filter(_.getStr("subtype").contains("thinking_tokens")).flatMap(_.getNum("estimated_tokens")).maxOption.getOrElse(0.0)
  val compactBoundaries = evs.filter(_.getStr("subtype").contains("compact_boundary")).flatMap(_.get("compact_metadata").flatMap(_.getNum("pre_tokens")))
  val steerDenied = if os.exists(runDir / "hook.log") then os.read.lines(runDir / "hook.log").count(_ == "steer") else 0
  obj("workerRequests" -> worker.size, "workerOutputTokens" -> num(worker.map(_.out).sum.toDouble), "thinkingTokensSession" -> num(thinking),
    "workerCacheWriteTokens" -> num(worker.map(m => m.c5 + m.c1).sum.toDouble), "workerCacheReadTokens" -> num(worker.map(_.read).sum.toDouble),
    "workerInputTokens" -> num(worker.map(_.in).sum.toDouble), "maxWorkerPrompt" -> num(worker.map(_.prompt).maxOption.getOrElse(0L).toDouble),
    "bypassBash" -> bash.count(c => !c.contains("scala_repl_add") && BypassBashRe.findFirstIn(c).isDefined), "readCalls" -> reads.size,
    "readScala" -> reads.count(_.endsWith(".scala")), "steerDenied" -> steerDenied,
    "evals" -> now.size, "failedEvals" -> now.count(_.failed), "queryEvals" -> now.count(e => QueryRe.findFirstIn(e.code).isDefined),
    "parentRequests" -> parent.size, "parentOutputTokens" -> num(parent.map(_.out).sum.toDouble), "parentMaxContext" -> num(parent.map(_.prompt).maxOption.getOrElse(0L).toDouble),
    "parentMcpCalls" -> parent.flatMap(_.tools).count(_.name.startsWith("mcp__scala-semantic")), "parentReplEvals" -> parentNow.size, "parentReplOutputChars" -> parentNow.map(_.text.length).sum,
    "mdBuild" -> mdBuildMetrics(runDir, now),
    // long-context rate (prompt over 100K tokens bills at 5x for Haiku): requests and their summed prompt tokens, parent and worker
    "requestsOver100K" -> (parent ++ worker).count(_.prompt > 100000), "promptTokensOver100K" -> num((parent ++ worker).map(_.prompt).filter(_ > 100000).sum.toDouble),
    "sessions" -> sessionBreakdown(runDir, parent),
    "compactions" -> compactBoundaries.size, "compactPreTokens" -> arr(compactBoundaries.map(num)))

def hiddenOf(cfg: Cfg, repo: os.Path, runDir: os.Path): R[Option[ujson.Value]] = cfg.phase match
  case Phase.Task1 => hiddenSpecs(repo, runDir, cfg.dryRun).map(Some(_))
  case Phase.Task123 => hiddenTasks(repo, runDir, cfg.dryRun).map(Some(_))
  case _ => Right(None)

// sum of the sessions' modelUsage objects per model; window and output-limit fields take the maximum
def mergeUsage(results: Vector[ujson.Value]): ujson.Value =
  val per = results.flatMap(_.get("modelUsage")).flatMap(_.objOpt).flatMap(_.toVector)
  ujson.Obj.from(per.groupBy(_._1).toVector.sortBy(_._1).map { (model, entries) =>
    val fields = entries.flatMap(_._2.objOpt.map(_.toVector).getOrElse(Vector.empty)).groupBy(_._1).toVector.sortBy(_._1).flatMap { (k, vs) =>
      val ns = vs.flatMap(_._2.numOpt)
      if ns.isEmpty then None else Some(k -> num(if k == "contextWindow" || k == "maxOutputTokens" then ns.max else ns.sum))
    }
    model -> (ujson.Obj.from(fields): ujson.Value)
  })

def scoreRun(runDir: os.Path, qs: Vector[Question]): R[ujson.Value] =
  for
    meta <- readMeta(runDir)
    streamText <- attempt("stream")(os.read(runDir / "stream.jsonl"))
    hidden <- hiddenOf(meta.cfg, meta.repo, runDir)
  yield
    val cfg = meta.cfg
    val evs = streamEvents(streamText)
    val res = resultEvent(evs)
    val finalText = reconText(evs)
    val exclude = cfg.resumeFrom.fold(Set.empty[String])(uuidsOf)
    val msgs = transcriptsOf(runDir, exclude)
    val parent = msgs.filter(_.role == "parent"); val worker = msgs.filter(_.role == "worker")
    // ED-split: one result event per session (each fresh, cost not cumulative): the run's cost and usage are their sums
    val sessionResults = if cfg.split then sessionStreams(runDir).flatMap(p => resultEvent(streamEvents(os.read(p)))) else Vector.empty
    val modelUsage = if cfg.split then mergeUsage(sessionResults) else res.flatMap(_.get("modelUsage")).getOrElse(obj())
    val reportedByBucket = modelUsage.objOpt.map(_.toVector).getOrElse(Vector.empty)
      .map((k, v) => modelBucket(k) -> v.getNum("costUSD").getOrElse(0.0)).groupMapReduce(_._1)(_._2)(_ + _)
    val reported = if cfg.split then sessionResults.flatMap(_.getNum("total_cost_usd")).sum else res.flatMap(_.getNum("total_cost_usd")).getOrElse(0.0)
    val recomputed = msgs.map(costOf).sum
    // total_cost_usd of a resumed session is cumulative over the whole session: charge only this run's own messages
    val resumedReported = cfg.resumeFrom.flatMap(rf => Try(os.read(rf / "stream.jsonl")).toOption).flatMap(t => resultEvent(streamEvents(t))).flatMap(_.getNum("total_cost_usd"))
    val (ledgerCost, costMethod) = resumedReported match
      case Some(_) => (recomputed, "resumed session: recomputedUSD of this run's own transcript messages (resumed history excluded by uuid); reportedUSD is cumulative")
      case None => (math.max(reported, recomputed), "max(reportedUSD, recomputedUSD)")
    val ctx = parent.map(_.prompt)
    val workerPrompts = worker.map(_.prompt)
    // route usage is judged over the whole session: for a resumed phase, the resumed run's messages count too
    val resumedMsgs = cfg.resumeFrom.fold(Vector.empty[Msg])(rf => transcriptsOf(rf, Set.empty))
    val sessionMsgs = resumedMsgs ++ msgs
    def usageOf(ms: Vector[Msg]): (Int, Int, Int, Int, Vector[String]) =
      val p = ms.filter(_.role == "parent"); val w = ms.filter(_.role == "worker")
      (p.flatMap(_.tools).count(isReplCall), w.flatMap(_.tools).count(isReplCall), p.flatMap(_.tools).count(t => t.name == "Task" || t.name == "Agent"),
        ms.flatMap(_.tools).count(_.name.startsWith("mcp__scala-semantic")), w.map(_.model).distinct)
    val (parentRepl, workerRepl, agentCalls, mcpCalls, workerModels) = usageOf(sessionMsgs)
    val (thisParentRepl, thisWorkerRepl, thisAgentCalls, thisMcpCalls, thisWorkerModels) = usageOf(msgs)
    // code mode: the tool is REPL and its input carries the JS; inner tool calls may or may not appear as their own tool_use blocks
    def codeOf(t: Tool): String = t.input.getStr("code").getOrElse("")
    val replTools = sessionMsgs.flatMap(_.tools).filter(_.name == "REPL")
    val replWithSemantic = replTools.count(t => codeOf(t).contains("scala-semantic") || codeOf(t).contains("scala_semantic"))
    val replInInit = evs.find(e => e.getStr("type").contains("system") && e.getStr("subtype").contains("init")).flatMap(_.get("tools")).flatMap(_.arrOpt).exists(_.exists(_.strOpt.contains("REPL")))
    val replWithBridge = replTools.count(t => codeOf(t).contains("scala_repl_add"))
    val threads = sessionMsgs.filter(_.role == "worker").groupBy(_.thread)
    val maxPerThread = threads.view.mapValues(ms => ms.map(_.prompt).max.toDouble).toMap
    val unknownModels = msgs.filterNot(priceFor(_)._2).map(_.model).distinct
    def denialsOf(r: Option[ujson.Value]): Vector[ujson.Value] = r.flatMap(_.get("permission_denials")).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val denials = denialsOf(res)
    val resumedDenials = denialsOf(cfg.resumeFrom.flatMap(rf => Try(os.read(rf / "stream.jsonl")).toOption).flatMap(t => resultEvent(streamEvents(t))))
    val (armOk, armWhy) = cfg.arm match
      case Arm.F if cfg.edit => (thisWorkerRepl == 0 && thisAgentCalls == 0, s"edit: phaseParentReplExec=$thisParentRepl phaseWorkerReplExec=$thisWorkerRepl phaseAgentCalls=$thisAgentCalls")
      case Arm.F if cfg.direct => (thisParentRepl >= 1 && thisWorkerRepl == 0 && thisAgentCalls == 0, s"direct: phaseParentReplExec=$thisParentRepl phaseWorkerReplExec=$thisWorkerRepl phaseAgentCalls=$thisAgentCalls")
      case Arm.F | Arm.P | Arm.H => (thisWorkerRepl >= 1 && thisParentRepl == 0, s"phaseWorkerReplExec=$thisWorkerRepl phaseParentReplExec=$thisParentRepl phaseAgentCalls=$thisAgentCalls sessionAgentCalls=$agentCalls workerModels=${thisWorkerModels.mkString(",")}")
      case Arm.T2 | Arm.T2F => (agentCalls >= 1 && workerRepl >= 1, s"agentCalls=$agentCalls workerReplExec=$workerRepl workerModels=${workerModels.mkString(",")}")
      case Arm.B0 => (parentRepl + workerRepl == 0 && mcpCalls >= 1, s"scala_repl_add executions=${parentRepl + workerRepl} mcpCalls=$mcpCalls")
      // code mode must actually have been used: at least one REPL call, and a scala-semantic call inside it (in its code, or as an inner mcp tool_use block)
      case Arm.B1 => (parentRepl + workerRepl + replWithBridge == 0 && replTools.nonEmpty && mcpCalls + replWithSemantic >= 1, s"scala_repl_add executions=${parentRepl + workerRepl + replWithBridge} replToolCalls=${replTools.size} replCallsWithSemantic=$replWithSemantic mcpToolUseBlocks=$mcpCalls replToolInInit=$replInInit")
    // a denial only breaks the run when the denied tool belongs to the arm's own route; denied read-only shell is recorded, not fatal
    def routeDenied(d: ujson.Value): Boolean =
      val tool = d.getStr("tool_name").getOrElse("")
      val cmd = d.get("tool_input").flatMap(_.getStr("command")).getOrElse("")
      cfg.arm match
        case Arm.B0 => tool.startsWith("mcp__scala-semantic")
        case Arm.B1 => tool.startsWith("mcp__scala-semantic") || tool == "REPL"
        case Arm.T2 | Arm.T2F | Arm.F | Arm.P | Arm.H => (!cfg.noWorker && (tool == "Agent" || tool == "Task")) || (tool == "Bash" && cmd.contains("scala_repl_add"))
    val routeDenials = (resumedDenials ++ denials).filter(routeDenied)
    val engaged = armOk && routeDenials.isEmpty
    val why = s"$armWhy permissionDenials=${denials.size}"
    val correctness = cfg.phase match
      case p if p.editing => obj("hiddenSpecs" -> hidden.getOrElse(ujson.Null))
      case p => scoreRecon(p, qs, finalText)
    obj("runId" -> meta.runId, "arm" -> cfg.arm.toString, "phase" -> cfg.phase.tag, "rep" -> cfg.rep, "dryRun" -> cfg.dryRun, "model" -> cfg.model,
      "capUsd" -> cfg.capUsd, "wallSeconds" -> meta.wallSeconds, "prepSeconds" -> meta.prepSeconds, "warmSeconds" -> meta.warmSeconds,
      "claudeExit" -> meta.claudeExit, "sessionId" -> meta.sessionId, "removedEnv" -> strs(meta.removedEnv), "removedPath" -> strs(meta.removedPath),
      "cost" -> obj("reportedUSD" -> reported, "reportedByModel" -> numObj(reportedByBucket), "modelUsage" -> modelUsage,
        "recomputedUSD" -> recomputed,
        "reportedIncrementalUSD" -> resumedReported.fold(ujson.Null: ujson.Value)(r => num(reported - r)), "ledgerCostUSD" -> ledgerCost, "costMethod" -> costMethod,
        "recomputedByRole" -> numObj(Map("parent" -> parent.map(costOf).sum, "worker" -> worker.map(costOf).sum)),
        "recomputedByModel" -> numObj(msgs.groupMapReduce(m => modelBucket(m.model))(costOf)(_ + _)),
        "unpricedModels" -> strs(unknownModels)),
      "usage" -> obj("parentTurns" -> parent.size, "workerRequests" -> worker.size,
        "toolCallsParent" -> numObj(toolCounts(parent)), "toolCallsWorker" -> numObj(toolCounts(worker)),
        "parentContextPerTurn" -> arr(ctx.map(c => num(c.toDouble))), "parentContextPeak" -> num(ctx.maxOption.getOrElse(0L).toDouble), "parentContextSum" -> num(ctx.sum.toDouble),
        "workerPromptPerRequest" -> arr(workerPrompts.map(c => num(c.toDouble))), "workerRequestsOver100K" -> workerPrompts.count(_ > 100000),
        "workerThreads" -> threads.size, "workerThreadsThisPhase" -> worker.map(_.thread).distinct.size, "maxWorkerPromptPerThread" -> numObj(maxPerThread),
        "replToolCalls" -> replTools.size, "replCallsWithSemantic" -> replWithSemantic, "replCallsWithBridge" -> replWithBridge, "innerMcpToolUseBlocks" -> mcpCalls),
      "engagement" -> obj("checked" -> !cfg.dryRun, "engaged" -> engaged, "detail" -> why, "permissionDenials" -> arr(denials), "routeDenials" -> routeDenials.size,
        "scope" -> (if cfg.resumeFrom.isDefined then "whole session (resumed run + this run)" else "this run"),
        "routeUsageThisPhase" -> obj("agentCalls" -> thisAgentCalls, "workerReplExec" -> thisWorkerRepl, "parentReplExec" -> thisParentRepl, "mcpCalls" -> thisMcpCalls, "workerModels" -> strs(thisWorkerModels)), "mcpCalls" -> mcpCalls, "replToolInInit" -> replInInit),
      "hookDecisions" -> hookCounts(runDir),
      "skill" -> skillInfo(cfg.skillDir),
      "replEvals" -> (if cfg.arm.worker then evalStats(runDir +: cfg.resumeFrom.toVector) else ujson.Null),
      "chain" -> (if cfg.arm.chain then chainMetrics(runDir, exclude, parent, worker) else ujson.Null),
      "quota" -> obj("fiveHourBefore" -> meta.quotaBefore.fold(ujson.Null: ujson.Value)(num), "fiveHourAfter" -> quotaOf(streamText).fold(ujson.Null: ujson.Value)(q => num(q.utilization)),
        "resetsAt" -> quotaOf(streamText).fold(ujson.Null: ujson.Value)(q => num(q.resetsAt.toDouble))),
      "typed" -> typedMetrics(runDir, evs, worker, evalsSplit(runDir, exclude)._2, parent, evalsSplit(runDir, exclude, parent = true)._2),
      "valid" -> (cfg.dryRun || engaged),
      "correctness" -> correctness)

// ---- run -------------------------------------------------------------------------------------------
def resumeOf(cfg: Cfg): R[Option[(os.Path, String)]] = cfg.resumeFrom match
  case Some(rf) if cfg.phase == Phase.Task1 || cfg.arm.chain =>
    for
      s <- attempt("recon stream")(os.read(rf / "stream.jsonl"))
      sid <- initSession(streamEvents(s)).toRight("no session_id in recon stream")
      repo <- if cfg.arm.chain then readMeta(rf).flatMap(m => ensure(m.repo)) else ensure(rf / "repo")
    yield Some((repo, sid))
  case _ => Right(None)

// tag: "" or "-n" (ED-split session n): stream, stderr and the fake session id carry it; stop = false keeps the REPL running for the next session
def launch(cfg: Cfg, qs: Vector[Question], args: Vector[String], env: Map[String, String], repo: os.Path, runDir: os.Path, tag: String = "", stop: Boolean = true): R[(Int, Double)] =
  val (res, wall) = timed(
    if cfg.dryRun then
      val fake = obj("type" -> "result", "subtype" -> "success", "is_error" -> false, "total_cost_usd" -> 0,
        "result" -> (if cfg.phase.editing then "(dry-run)" else fakeReconText(cfg.phase, qs)), "modelUsage" -> obj())
      val init = obj("type" -> "system", "subtype" -> "init", "session_id" -> s"dry-run-session$tag")
      attempt("fake stream")(os.write.over(runDir / s"stream$tag.jsonl", ujson.write(init) + "\n" + ujson.write(fake) + "\n")).map(_ => 0)
    else
      attempt("claude")(os.proc(args).call(cwd = repo, env = env, propagateEnv = false, check = false,
        stdout = os.PathRedirect(runDir / s"stream$tag.jsonl"), stderr = os.PathRedirect(runDir / s"stderr$tag.txt"), timeout = 2700000L).exitCode))
  val stopped = if stop && cfg.arm.worker && !(cfg.arm.keepsRepl && !cfg.isLast) then Some(stopRepl(repo, cfg.skillDir)) else None
  stopped.foreach(s => println(s"repl stop: ${s.fold(e => s"FAILED $e", _ => "ok")}"))
  for
    code <- res
    _ <- stopped.getOrElse(Right(()))
  yield (code, wall)

// ED-split sessions: stream-1.jsonl .. stream-3.jsonl in the run dir (stream.jsonl is their concatenation)
def sessionStreams(runDir: os.Path): Vector[os.Path] =
  if !os.exists(runDir) then Vector.empty else os.list(runDir).filter(_.last.matches("""stream-\d+\.jsonl""")).sortBy(_.last).toVector

// the handoff the session wrote: archived as handoff-n.md in the run dir and removed from the repo (the next session's Write then needs no prior Read); without a file, the end of its final message
def takeHandoff(repo: os.Path, runDir: os.Path, n: Int, tag: String): R[Option[String]] =
  attempt("handoff") {
    val p = repo / HandoffRel
    if os.exists(p) then
      val t = os.read(p).take(4000)
      os.copy.over(p, runDir / s"handoff-$n.md", createFolders = true)
      os.remove(p)
      Some(t)
    else
      val fin = Try(os.read(runDir / s"stream$tag.jsonl")).toOption.flatMap(t => resultEvent(streamEvents(t))).flatMap(_.getStr("result")).getOrElse("")
      os.write.over(runDir / s"handoff-$n.missing.txt", "no handoff file written; the final message is passed on instead\n")
      Some("(the previous session wrote no handoff file; its final message follows)\n" + fin.takeRight(1500))
  }

val MinSessionBudget = 0.05
// ED-split: one fresh claude -p session per plan task in the same repo copy, the REPL session warm across them (stopped once, at the end). Session n gets the remainder of the run cap
// (cap minus what the earlier sessions reported), so the whole run stays within it; a remainder under MinSessionBudget ends the series (that run fails its hidden specs).
def launchSplit(cfg: Cfg, qs: Vector[Question], plan: String, suffix: String, mcpFile: os.Path, env: Map[String, String], repo: os.Path, runDir: os.Path): R[(Int, Double)] =
  final case class St(handoff: Option[String], exit: Int, wall: Double, spent: Double)
  def spentIn(tag: String): Double = Try(os.read(runDir / s"stream$tag.jsonl")).toOption.flatMap(t => resultEvent(streamEvents(t))).flatMap(_.getNum("total_cost_usd")).getOrElse(0.0)
  val series = attempt("handoff dir")(os.makeDir.all(repo / HandoffRel / os.up)).flatMap(_ =>
    SplitTasks.foldLeft[R[St]](Right(St(None, 0, 0.0, 0.0))) { (acc, n) =>
      acc.flatMap { st =>
        val remaining = cfg.capUsd - st.spent
        if remaining < MinSessionBudget then
          println(s"split: session $n skipped, remaining budget $$${f"$remaining%.4f"}")
          Right(st)
        else
          val tag = s"-$n"
          val args =
            if cfg.sysInstr then claudeArgs(cfg, task123SplitPrompt(plan, n, repo, st.handoff, inSystem = true), mcpFile, None, None, remaining, Some((suffix + splitWriteRule(n, repo)).trim))
            else claudeArgs(cfg, task123SplitPrompt(plan, n, repo, st.handoff) + suffix, mcpFile, None, None, remaining)
          for
            _ <- attempt("write command")(os.write.over(runDir / s"command$tag.txt", envPrefixOf(cfg) + args.map(shQuote).mkString(" \\\n  ") + "\n"))
            ran <- launch(cfg, qs, args, env, repo, runDir, tag, stop = false)
            sid = Try(os.read(runDir / s"stream$tag.jsonl")).toOption.flatMap(t => initSession(streamEvents(t))).getOrElse("unknown")
            _ <- if cfg.dryRun then Right(()) else copyTranscripts(repo, sid, runDir)
            handoff <- if n < SplitTasks.last then takeHandoff(repo, runDir, n, tag) else Right(None)
          yield St(handoff, if ran._1 != 0 then ran._1 else st.exit, st.wall + ran._2, st.spent + spentIn(tag))
      }
    })
  val stopped = stopRepl(repo, cfg.skillDir)
  println(s"repl stop: ${stopped.fold(e => s"FAILED $e", _ => "ok")}")
  for
    st <- series
    _ <- attempt("concatenate streams")(os.write.over(runDir / "stream.jsonl", sessionStreams(runDir).map(os.read(_)).mkString))
  yield (st.exit, st.wall)

def appendLedger(score: ujson.Value, meta: Meta): R[Unit] =
  val c = score("cost")
  val cost = c("ledgerCostUSD").num
  attempt("ledger")(os.write.append(LedgerFile, ujson.write(obj("runId" -> meta.runId, "arm" -> meta.cfg.arm.toString, "phase" -> meta.cfg.phase.tag,
    "rep" -> meta.cfg.rep, "costUSD" -> cost, "costReportedUSD" -> c("reportedUSD"), "costRecomputedUSD" -> c("recomputedUSD"), "costMethod" -> c("costMethod"),
    "modelUsage" -> c("modelUsage"), "skillDir" -> meta.cfg.skillDir.toString, "startedAt" -> meta.startedAt)) + "\n", createFolders = true))

def copyKnowledge(repo: os.Path, runDir: os.Path): R[Unit] =
  attempt("copy knowledge") {
    val d = repo / ".repl-session"
    Vector("helpers.scala", "notes.jsonl").foreach(n => if os.exists(d / n) then os.copy.over(d / n, runDir / "knowledge" / n, createFolders = true))
  }

def taskPrompt(phase: Phase, plan: String, qs: Vector[Question]): String = phase match
  case Phase.Task1 => task1Prompt(plan)
  case Phase.Task123 => task123Prompt(plan)
  case _ => reconPrompt(phase, qs)

def runOne(cfg: Cfg): R[(os.Path, ujson.Value)] =
  for
    qs <- loadQuestions(cfg.qset)
    _ <- if cfg.dryRun then Right(()) else gate(cfg.capUsd)
    quotaBefore <- quotaGuard(cfg)
    index <- if cfg.direct || cfg.preload || cfg.edNew then attempt("query index")(indexFor(cfg, os.read(cfg.skillDir / "query-index.txt").trim)) else Right("")
    _ <- ensure(replAddOf(cfg.skillDir))
    runId = (if cfg.edit then s"${cfg.phase.tag}-${cfg.variant}-" else if cfg.arm.chain then s"${cfg.phase.tag}-${cfg.qset}-${cfg.arm}-" else s"${cfg.phase.tag}-${cfg.arm}-") + s"${cfg.rep}-${System.currentTimeMillis() / 1000}"
    runDir = cfg.work / runId
    _ <- attempt("mkdir runDir")(os.makeDir.all(runDir))
    plan <- if cfg.phase.editing then sh(Seq("git", "-C", TargetRepo.toString, "show", s"$ImplCommit:$PlanPath"), TargetRepo, merge = false) else Right("")
    resume <- resumeOf(cfg)
    prepared <- resume.fold(exportAndPrepare(runDir))((repo, _) => Right((repo, 0.0)))
    (repo, prepSeconds) = prepared
    suffix = if cfg.arm.chain then chainSuffix(cfg, index) else if cfg.mcpOnly then McpOnlySuffix else armSuffix(cfg.arm, cfg.phase)
    system = if cfg.sysInstr then Some(suffix.trim) else None // ED-compact: the whole suffix; ED-split-compact: launchSplit builds the per-session system prompt
    prompt = (if cfg.split then task123SplitPrompt(plan, SplitTasks.head, repo, None, cfg.sysInstr) else taskPrompt(cfg.phase, plan, qs)) + (if cfg.sysInstr then "" else suffix) // ED-split: this is session 1; launchSplit builds the others
    mcpFile = runDir / "mcp.json"
    _ <- attempt("write mcp.json")(os.write.over(mcpFile, ujson.write(mcpConfig(cfg.arm, repo), indent = 2)))
    agents <- if cfg.arm.worker && !cfg.noWorker then
      attempt("worker prompt")(os.read(cfg.skillDir / "investigator.md")).flatMap(workerBaseFor(cfg, _)).map { base =>
        val j = agentsJson(base, repo, cfg.skillDir, cfg.workerEffort, if cfg.preload then index else "")
        os.write.over(runDir / "agents.json", j)
        Some(j)
      }
    else Right(None)
    _ <- writeHook(cfg, repo, runDir)
    prevCost = if cfg.arm.chain then cfg.resumeFrom.flatMap(rf => Try(os.read(rf / "stream.jsonl")).toOption).flatMap(t => resultEvent(streamEvents(t))).flatMap(_.getNum("total_cost_usd")).getOrElse(0.0) else 0.0
    args = claudeArgs(cfg, prompt, mcpFile, agents, resume.map(_._2), cfg.capUsd + prevCost, if cfg.split then None else system)
    childEnv = (sys.env - CodeModeVar) ++ (if cfg.arm.worker then replEnv(repo) else Map.empty) ++ (if cfg.arm == Arm.B1 then Map(CodeModeVar -> "1") else Map.empty) ++ (if cfg.autoCompact then Map(CompactEnvVar -> CompactPct) else Map.empty)
    (env, removedEnv, removedPath) = cleanEnv(childEnv)
    envPrefix = envPrefixOf(cfg)
    _ <- attempt("write command.txt")(os.write.over(runDir / "command.txt", envPrefix + args.map(shQuote).mkString(" \\\n  ") + "\n"))
    warmSeconds <- if cfg.arm.worker && !(cfg.arm.keepsRepl && resume.isDefined) then warmRepl(repo, cfg.skillDir) else Right(0.0)
    started = java.time.Instant.now().toString
    ran <- if cfg.split then launchSplit(cfg, qs, plan, suffix, mcpFile, env, repo, runDir) else launch(cfg, qs, args, env, repo, runDir)
    _ <- if cfg.arm.chain then copyKnowledge(repo, runDir) else Right(())
    streamText <- attempt("stream")(os.read(runDir / "stream.jsonl"))
    sid = initSession(streamEvents(streamText)).getOrElse("unknown")
    _ <- if cfg.dryRun || cfg.split then Right(()) else copyTranscripts(repo, sid, runDir) // ED-split copied each session's transcript already
    meta = Meta(runId, cfg, repo, sid, ran._2, prepSeconds, warmSeconds, ran._1, started, removedEnv, removedPath, quotaBefore)
    _ <- attempt("write run.json")(os.write.over(runDir / "run.json", ujson.write(metaJson(meta), indent = 2)))
    score <- scoreRun(runDir, qs)
    _ <- attempt("write score.json")(os.write.over(runDir / "score.json", ujson.write(score, indent = 2)))
    _ <- if cfg.dryRun then Right(()) else appendLedger(score, meta)
  yield (runDir, score)

val CodeModeVar = "CLAUDE_CODE_EXPERIMENTAL_CODE_MODE"
val CompactEnvVar = "CLAUDE_AUTOCOMPACT_PCT_OVERRIDE"
def envPrefixOf(cfg: Cfg): String = (if cfg.arm == Arm.B1 then s"env $CodeModeVar=1 " else "") + (if cfg.autoCompact then s"env $CompactEnvVar=$CompactPct " else "")

def describe(runDir: os.Path, score: ujson.Value): String =
  val corr = score("correctness")
  val tail = corr.get("hiddenSpecs") match
    case Some(h) if h.get("skipped").exists(_.boolOpt.contains(true)) =>
      "would run:\n" + (h("wouldCopy").arr ++ h("wouldRun").arr).map(_.str).mkString("\n")
    case Some(h) =>
      "hidden specs:\n" + h.get("perTask").flatMap(_.arrOpt).map(ts => "  per task: " + ts.map(t => s"T${t.getNum("task").map(_.toInt).getOrElse(0)}=" + (if t.get("pass").flatMap(_.boolOpt).contains(true) then "pass" else "FAIL")).mkString(" ") + "\n").getOrElse("") + h.get("results").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty).map { r =>
        s"  ${r.getStr("cmd").getOrElse("?")}: exit=${r.getNum("exit").map(_.toInt)} pass=${r.get("pass").flatMap(_.boolOpt)} total=${r.get("counts").flatMap(_.getNum("total")).map(_.toInt)} failed=${r.get("counts").flatMap(_.getNum("failed")).map(_.toInt)}"
      }.mkString("\n")
    case None => s"recon: ${corr.get("passed").map(_.num.toInt)}/${corr.get("of").map(_.num.toInt)}"
  s"run: $runDir\nscore: ${runDir / "score.json"}\ncommand: ${runDir / "command.txt"}\nvalid=${score("valid")}\n$tail"

def cmdRun(f: Map[String, String]): R[String] =
  parseCfg(f).flatMap(runOne).map((dir, score) => describe(dir, score))

// one summary line per run, for the matrix
def oneLine(score: ujson.Value): String =
  val c = score("correctness")
  val corr = c.get("hiddenSpecs") match
    case Some(h) => h.get("results").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
      .map(r => if r.get("pass").flatMap(_.boolOpt).contains(true) then "ok" else "FAIL").mkString("specs=", "/", "")
    case None => s"recon=${c.get("passed").map(_.num.toInt).getOrElse(0)}/${c.get("of").map(_.num.toInt).getOrElse(0)} unsupported=${c.get("unsupportedClaims").map(_.num.toInt).getOrElse(0)}"
  val q = score("quota")
  def u(k: String) = q.get(k).flatMap(_.numOpt).fold("?")(x => f"$x%.2f")
  s"${score("runId").str} valid=${score("valid").bool} cost=${f"${score("cost")("ledgerCostUSD").num}%.4f"} $corr wall=${score("wallSeconds").num.toInt}s util=${u("fiveHourBefore")}->${u("fiveHourAfter")}"

def parseList[A](s: String, p: String => Option[A], what: String): R[Vector[A]] =
  s.split(',').toVector.map(_.trim).filter(_.nonEmpty)
    .foldLeft[R[Vector[A]]](Right(Vector.empty))((acc, x) => acc.flatMap(v => p(x).map(v :+ _).toRight(s"bad $what: $x")))

// for each rep, for each arm: recon, then task1 resumed from that recon run; a STOP: error (budget or quota) ends the matrix
def cmdMatrix(f: Map[String, String]): R[String] =
  for
    work <- need(f, "work")
    arms <- need(f, "arms").flatMap(parseList(_, a => Try(Arm.valueOf(a)).toOption, "arm"))
    reps <- need(f, "reps").flatMap(parseList(_, _.toIntOption, "rep"))
    capRecon <- f.get("cap-recon").fold(Right(0.60))(c => c.toDoubleOption.toRight(s"bad --cap-recon $c"))
    capTask <- f.get("cap-task1").fold(Right(0.45))(c => c.toDoubleOption.toRight(s"bad --cap-task1 $c"))
  yield
    val smoke = f.get("phase").contains("smoke-recon")
    val dry = f.contains("dry-run")
    val base = Map("work" -> work) ++ f.get("skill-dir").map("skill-dir" -> _) ++ (if dry then Map("dry-run" -> "true") else Map.empty[String, String])
    def exec(flags: Map[String, String]): R[(os.Path, ujson.Value)] = parseCfg(flags).flatMap(runOne)
    // prints one line; true = stop the whole matrix
    def report(arm: Arm, rep: Int, phase: String, r: R[(os.Path, ujson.Value)]): Boolean = r match
      case Left(e) =>
        println(s"$arm rep=$rep $phase FAILED: $e")
        e.startsWith("STOP:")
      case Right((_, sc)) =>
        println(oneLine(sc))
        false
    def loop(js: List[(Int, Arm)], done: Int): Int = js match
      case Nil => done
      case (rep, arm) :: rest =>
        val phase = if smoke then "smoke-recon" else "recon"
        val rr = exec(base ++ Map("arm" -> arm.toString, "phase" -> phase, "rep" -> rep.toString, "cap-usd" -> capRecon.toString))
        if report(arm, rep, phase, rr) then done + 1
        else
          val second = rr match
            case Right((dir, sc)) if !smoke && (dry || sc("claudeExit").num.toInt == 0) =>
              Some(report(arm, rep, "task1", exec(base ++ Map("arm" -> arm.toString, "phase" -> "task1", "rep" -> rep.toString, "cap-usd" -> capTask.toString, "resume-from" -> dir.toString))))
            case _ => None
          if second.contains(true) then done + 2 else loop(rest, done + 1 + second.fold(0)(_ => 1))
    val jobs = (for rep <- reps; arm <- arms yield (rep, arm)).toList
    val n = loop(jobs, 0)
    f"matrix: $n run(s) executed; ledger spent $$${spent}%.4f of $$$Ceiling%.2f"

def cmdScore(f: Map[String, String]): R[String] =
  for
    dir <- need(f, "run").map(os.Path(_, os.pwd))
    meta <- readMeta(dir)
    qs <- loadQuestions(meta.cfg.qset)
    score <- scoreRun(dir, qs)
    _ <- attempt("write score.json")(os.write.over(dir / "score.json", ujson.write(score, indent = 2)))
  yield ujson.write(score, indent = 2)

// ---- persistent-worker phase 4: chains of recon phases (A -> A2 -> B) per arm F|P|H ------------------
def runWithRetry(cfg: Cfg): R[(os.Path, ujson.Value)] =
  runOne(cfg) match
    case Left(e) if e.contains("prepare failed") =>
      println(s"prepare failed, retrying once: ${e.take(300)}")
      runOne(cfg)
    case other => other

def chainBrief(sc: ujson.Value): String =
  sc.get("chain").filter(_ != ujson.Null).fold("") { c =>
    def n(k: String) = c.getNum(k).map(_.toInt).getOrElse(0)
    s" wreq=${n("workerRequests")} threads=${n("workerThreadsThisPhase")} maxWP=${n("maxWorkerPrompt") / 1000}K evals=${n("evals")}/${n("failedEvals")}f saves=${n("saveHelperCalls")} priorUse=${n("priorHelperCallEvals")} notes=${n("noteCalls")} send=${n("parentSendMessage")} agent=${n("parentAgentCalls")}"
  }

def cmdChain(f: Map[String, String]): R[String] =
  for
    arm <- need(f, "arm").flatMap(a => Try(Arm.valueOf(a)).toEither.left.map(_ => s"unknown arm $a")).filterOrElse(_.chain, "chain arms are F, P, H")
    rep <- need(f, "rep").flatMap(r => r.toIntOption.toRight(s"bad --rep $r"))
    work <- need(f, "work").map(os.Path(_, os.pwd))
    cap <- f.get("cap-phase").fold(Right(0.10))(c => c.toDoubleOption.toRight(s"bad --cap-phase $c"))
    out <-
      val sets = f.get("sets").map(_.split(',').toList.map(_.trim)).getOrElse(List("A", "A2", "B"))
      val smoke = f.contains("smoke")
      val dry = f.contains("dry-run")
      val model = f.getOrElse("model", "haiku")
      val skill = f.get("skill-dir").map(p => os.Path(expandHome(p), os.pwd)).getOrElse(SkillDir)
      val chainId = s"$arm-$rep-${System.currentTimeMillis() / 1000}"
      def go(i: Int, rest: List[String], prev: Option[os.Path], acc: Vector[String]): Vector[String] = rest match
        case Nil => acc
        case set :: tail =>
          val cfg = Cfg(arm, if smoke then Phase.Smoke else Phase.Recon, rep, work, if smoke then 0.04 else cap, model, dry, prev.filter(_ => arm.keepsRepl), skill, set, chainId, i, tail.isEmpty)
          runWithRetry(cfg) match
            case Left(e) => acc :+ s"$arm rep=$rep set=$set FAILED: $e"
            case Right((_, sc)) if !dry && sc("claudeExit").num.toInt != 0 && arm.keepsRepl =>
              acc :+ (oneLine(sc) + chainBrief(sc)) :+ s"$arm rep=$rep chain stopped: claude exit ${sc("claudeExit").num.toInt}"
            case Right((dir, sc)) => go(i + 1, tail, Some(dir), acc :+ (oneLine(sc) + chainBrief(sc)))
      val lines = go(1, sets, None, Vector.empty)
      val text = lines.mkString("\n") + f"\nchain $chainId done; ledger spent $$${spent}%.4f of $$$Ceiling%.2f"
      if lines.exists(_.contains("FAILED: STOP:")) then Left(text) else Right(text)
  yield out

final case class Row(arm: String, rep: Int, set: String, pos: Int, cost: Double, parent: Double, worker: Double, wreq: Double, threads: Double, maxWP: Double,
    evals: Double, failed: Double, saves: Double, reuse: Double, notes: Double, consults: Double, pass: Double, of: Double, valid: Boolean, wall: Double)

def rowOf(run: ujson.Value, sc: ujson.Value): Option[Row] =
  for
    chain <- sc.get("chain").filter(_ != ujson.Null)
    cid <- run.getStr("chainId").filter(_.nonEmpty)
    if run.getStr("phase").contains("recon")
  yield
    def c(k: String) = chain.getNum(k).getOrElse(0.0)
    val role = sc("cost")("recomputedByRole")
    val corr = sc("correctness")
    Row(sc("arm").str, sc("rep").num.toInt, run.getStr("qset").getOrElse("A"), run.getNum("pos").map(_.toInt).getOrElse(1), sc("cost")("ledgerCostUSD").num,
      role.getNum("parent").getOrElse(0.0), role.getNum("worker").getOrElse(0.0), c("workerRequests"), c("workerThreadsThisPhase"), c("maxWorkerPrompt") / 1000,
      c("evals"), c("failedEvals"), c("saveHelperCalls"), c("priorHelperCallEvals"), c("noteCalls"), c("helpersConsults") + c("notesConsults"),
      corr.getNum("passed").getOrElse(0.0), corr.getNum("of").getOrElse(0.0), sc("valid").bool, sc("wallSeconds").num)

def mean(xs: Seq[Double]): Double = if xs.isEmpty then 0.0 else xs.sum / xs.size

def cmdReport(f: Map[String, String]): R[String] =
  need(f, "work").map(os.Path(_, os.pwd)).flatMap { work =>
    attempt("report") {
      val rows = os.list(work).filter(os.isDir).sortBy(_.last).toVector.flatMap { d =>
        if os.exists(d / "run.json") && os.exists(d / "score.json") then
          for run <- parseJson(os.read(d / "run.json"))
              sc <- parseJson(os.read(d / "score.json"))
              r <- rowOf(run, sc)
          yield r
        else None
      }.filterNot(_.arm.isEmpty)
      val armOrder = Vector("F", "P", "H")
      val sorted = rows.sortBy(r => (armOrder.indexOf(r.arm), r.rep, r.pos))
      def f2(x: Double) = f"$x%.3f"
      def f1(x: Double) = f"$x%.1f"
      val head1 = "| arm | rep | set | cost | parent | worker | wreq | thr | maxWP K | evals | failed | saves | prior use | notes | consults | score | valid | wall s |\n|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|"
      val body1 = sorted.map(r => s"| ${r.arm} | ${r.rep} | ${r.set} | ${f2(r.cost)} | ${f2(r.parent)} | ${f2(r.worker)} | ${r.wreq.toInt} | ${r.threads.toInt} | ${r.maxWP.toInt} | ${r.evals.toInt} | ${r.failed.toInt} | ${r.saves.toInt} | ${r.reuse.toInt} | ${r.notes.toInt} | ${r.consults.toInt} | ${r.pass.toInt}/${r.of.toInt} | ${r.valid} | ${r.wall.toInt} |")
      val head2 = "| arm | set | n | cost | parent | worker | wreq | evals | failed | saves | prior use | notes | score |\n|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"
      val groups = for a <- armOrder; s <- Vector("A", "A2", "B"); g = rows.filter(r => r.arm == a && r.set == s); if g.nonEmpty yield (a, s, g)
      val body2 = groups.map((a, s, g) => s"| $a | $s | ${g.size} | ${f2(mean(g.map(_.cost)))} | ${f2(mean(g.map(_.parent)))} | ${f2(mean(g.map(_.worker)))} | ${f1(mean(g.map(_.wreq)))} | ${f1(mean(g.map(_.evals)))} | ${f1(mean(g.map(_.failed)))} | ${f1(mean(g.map(_.saves)))} | ${f1(mean(g.map(_.reuse)))} | ${f1(mean(g.map(_.notes)))} | ${f1(mean(g.map(_.pass)))}/8 |")
      def m(a: String, sets: Set[String]) = mean(rows.filter(r => r.arm == a && sets(r.set)).map(_.cost))
      val acc = Vector("A2", "B").map(s => s"$s: F ${f2(m("F", Set(s)))} P ${f2(m("P", Set(s)))} H ${f2(m("H", Set(s)))}") :+ s"A2+B: F ${f2(m("F", Set("A2", "B")))} P ${f2(m("P", Set("A2", "B")))} H ${f2(m("H", Set("A2", "B")))}"
      (Vector("per phase", head1) ++ body1 ++ Vector("", "means", head2) ++ body2 ++ Vector("", "mean cost by set", acc.mkString("\n"))).mkString("\n")
    }
  }

// ---- typed-footprint arms: base (skill snapshot), Q (new skill), QS (+ steering hook), QSE (+ worker effort low), D (new skill, no worker: the parent uses scala_repl_add), QI (Q + query index in the worker definition); one standalone recon phase each ----
val BaselineSkill = "~/.skill-backups/scala-repl-pre-typed-20261204"
// D is the baseline of the md/build round: the skill before mdOutline/mdSection/.../compile/test/testsOf existed (old index, old repl-init); DM = D with the current skill and its new index
val PreMdBuildSkill = "~/.skill-backups/scala-repl-pre-mdbuild"

def typedFlags(arm: String): R[Map[String, String]] = arm match
  case "base" => Right(Map("skill-dir" -> BaselineSkill))
  case "Q" => Right(Map.empty)
  case "QS" => Right(Map("steer" -> "true"))
  case "QSE" => Right(Map("steer" -> "true", "worker-effort" -> "low"))
  case "D" => Right(Map("skill-dir" -> PreMdBuildSkill)) // the pre-mdbuild skill snapshot, no worker: the parent uses scala_repl_add itself (Cfg.direct)
  case "DM" => Right(Map.empty) // D with the current skill: new index with the md and build/test helpers (Cfg.direct, Cfg.json)
  case "QI" => Right(Map.empty) // Q's skill, worker definition carries the query index (Cfg.preload)
  case "DJ" => Right(Map.empty) // D + the index line about .json (Cfg.json)
  case "M" => Right(Map.empty) // MCP-direct: arm B0 (no worker, no REPL), the parent hook allows only mcp__scala-semantic__* (Cfg.mcpOnly)
  case EdOld => Right(Map("skill-dir" -> BaselineSkill)) // task1 editing arm: old skill, parent edits and verifies with Bash mill (Cfg.edit)
  case EdNew => Right(Map.empty) // task1 editing arm: current skill and index, Bash mill refused by the hook, verification through compile/test (Cfg.edNew)
  case EdSplit => Right(Map.empty) // task123 editing arm: ED-new, one fresh session per plan task, handoff file between them (Cfg.split)
  case EdSplitCompact => Right(Map.empty) // task123 editing arm: ED-split with CLAUDE_AUTOCOMPACT_PCT_OVERRIDE in every session, tool instructions in --append-system-prompt (Cfg.split, Cfg.autoCompact)
  case EdCompact => Right(Map.empty) // task123 editing arm: ED-new, auto-compaction forced near 90K tokens by CLAUDE_AUTOCOMPACT_PCT_OVERRIDE (Cfg.autoCompact)
  case "QJ" => Right(Map.empty) // QI + compact hand-back (code as eval references) + the .json line (Cfg.compact)
  case other => Left(s"unknown typed arm $other (base|Q|QS|QSE|D|DM|QI|DJ|QJ|M|ED-old|ED-new|ED-split|ED-compact|ED-split-compact)")

def typedBrief(sc: ujson.Value): String =
  sc.get("typed").fold("") { t =>
    def n(k: String) = t.getNum(k).getOrElse(0.0)
    s" wreq=${n("workerRequests").toInt} out=${n("workerOutputTokens").toInt} think~${n("thinkingTokensSession").toInt} cw=${n("workerCacheWriteTokens").toInt / 1000}K maxWP=${n("maxWorkerPrompt").toInt / 1000}K bypass=${n("bypassBash").toInt}+${n("readScala").toInt} denied=${n("steerDenied").toInt} evals=${n("evals").toInt}/${n("failedEvals").toInt}f q=${n("queryEvals").toInt} preq=${n("parentRequests").toInt} pout=${n("parentOutputTokens").toInt} pctx=${n("parentMaxContext").toInt / 1000}K peval=${n("parentReplEvals").toInt} pchars=${n("parentReplOutputChars").toInt} mcp=${n("parentMcpCalls").toInt} md=${t.get("mdBuild").flatMap(_.getNum("mdChars")).getOrElse(0.0).toInt} build=${t.get("mdBuild").flatMap(_.getNum("buildChars")).getOrElse(0.0).toInt} mills=${t.get("mdBuild").flatMap(_.getNum("millInvocations")).getOrElse(0.0).toInt}"
  }

// typed --arm base|Q|QS|QSE|D|DM|QI|DJ|QJ|M --set A|A2|B|DOC --rep n --work dir [--cap-usd 0.12] [--model haiku] [--dry-run]
// ED-old | ED-new: plan Task 1 (editing, scored by the hidden specs) in a fresh Haiku session, no worker; --phase task1 is the default and the only phase for them.
// Cap: every earlier task1 run in the ledger cost 0.25-0.46 (Sonnet, resumed session); +50% headroom is over 0.40, so the cap is the 0.40 maximum. runOne refuses a run when spent + cap > Ceiling.
val EdCapUsd = "0.40"
// task123 (plan tasks 1-3, one session): round 8 measured $0.023 per task1 run (Haiku, 17-19 requests, peak context ~50K); 3 tasks x ~4 (context grows with the files read) is ~$0.09,
// so the cap of 0.20 is ~2x that (below the 0.30 maximum). A run stopped by the cap is a failed run, not a cheaper one: raise it only after a first run shows its real cost. runOne refuses a run when spent + cap > Ceiling.
// ED-split gets the remainder of this cap per session (launchSplit), so the whole run stays within it. 0.80: round 9 showed a smaller visible budget makes the model stop early
val EdCapUsd123 = "0.80"
def isEdArm(arm: String): Boolean = arm == EdOld || arm == EdNew || arm == EdSplit || arm == EdCompact || arm == EdSplitCompact

def edBrief(sc: ujson.Value): String =
  val t = sc.get("typed").getOrElse(obj())
  def n(k: String) = t.get("mdBuild").flatMap(_.getNum(k)).getOrElse(0.0).toInt
  s" replChars=${n("replEvalChars")} readScala=${n("readScalaCalls")}/${n("readScalaChars")} md=${n("mdChars")} mill=${n("bashMillCalls")}/${n("bashMillChars")} helper=${n("buildEvalChars")} verify=${n("verifyRuns")} edits=${n("editCalls")}" + {
    def tn(k: String) = t.getNum(k).getOrElse(0.0).toInt
    s" req>100K=${tn("requestsOver100K")} tok>100K=${tn("promptTokensOver100K") / 1000}K compactions=${tn("compactions")} sessions=${t.get("sessions").flatMap(_.arrOpt).map(_.size).getOrElse(0)}"
  }

def gateLine(cap: Double): String =
  val s = spent
  f"gate: spent $$$s%.4f + cap $$$cap%.2f = $$${s + cap}%.4f vs ceiling $$$Ceiling%.2f: " + (if s + cap > Ceiling then "REFUSE" else "ok")

def cmdTyped(f: Map[String, String]): R[String] =
  for
    arm <- need(f, "arm")
    vf <- typedFlags(arm)
    phase = f.getOrElse("phase", if arm == EdSplit || arm == EdCompact || arm == EdSplitCompact then "task123" else if isEdArm(arm) then "task1" else "recon")
    _ <- if (arm == EdSplit || arm == EdCompact || arm == EdSplitCompact) && phase != "task123" then Left(s"arm $arm runs only --phase task123")
      else if isEdArm(arm) && phase != "task1" && phase != "task123" then Left(s"arm $arm runs only --phase task1|task123")
      else if !isEdArm(arm) && phase != "recon" then Left(s"arm $arm runs only --phase recon (task1|task123 are for ED-old|ED-new)") else Right(())
    flags = f ++ vf ++ Map("arm" -> (if arm == "M" then "B0" else "F"), "phase" -> phase, "variant" -> arm) ++ Map("model" -> f.getOrElse("model", "haiku"), "cap-usd" -> f.getOrElse("cap-usd", if phase == "task123" then EdCapUsd123 else if isEdArm(arm) then EdCapUsd else "0.12"))
    cfg <- parseCfg(flags)
    res <- runWithRetry(cfg)
  yield s"${arm} set=${f.getOrElse("set", "A")} " + oneLine(res._2) + typedBrief(res._2) + (if isEdArm(arm) then edBrief(res._2) else "") + "\n" + gateLine(cfg.capUsd)

final case class TRow(variant: String, set: String, rep: Int, cost: Double, wreq: Double, out: Double, think: Double, cw: Double, maxWP: Double, bypass: Double, denied: Double,
    evals: Double, qEvals: Double, pass: Double, of: Double, valid: Boolean, wall: Double, run: String,
    preq: Double = 0, pout: Double = 0, pctx: Double = 0, pevals: Double = 0, pchars: Double = 0, evalChars: Double = 0, mdChars: Double = 0, buildChars: Double = 0, mills: Double = 0)

def tRowOf(run: ujson.Value, sc: ujson.Value): Option[TRow] =
  for
    t <- sc.get("typed").filter(_ != ujson.Null)
    v <- run.getStr("variant").filter(v => v.nonEmpty && !isEdArm(v))
  yield
    def c(k: String) = t.getNum(k).getOrElse(0.0)
    def mb(k: String) = t.get("mdBuild").flatMap(_.getNum(k)).getOrElse(0.0)
    val corr = sc("correctness")
    TRow(v, run.getStr("qset").getOrElse("A"), sc("rep").num.toInt, sc("cost")("ledgerCostUSD").num, c("workerRequests"), c("workerOutputTokens"), c("thinkingTokensSession"),
      c("workerCacheWriteTokens"), c("maxWorkerPrompt"), c("bypassBash") + c("readScala"), c("steerDenied"), c("evals"), c("queryEvals"),
      corr.getNum("passed").getOrElse(0.0), corr.getNum("of").getOrElse(0.0), sc("valid").bool, sc("wallSeconds").num, sc("runId").str,
      c("parentRequests"), c("parentOutputTokens"), c("parentMaxContext"), c("parentReplEvals"), c("parentReplOutputChars"),
      mb("replEvalChars"), mb("mdChars"), mb("buildChars"), mb("millInvocations"))

// task1 editing arms (ED-old, ED-new): one row per run and the arm means; chars are tool-output characters (REPL = all evaluations, which include the md and compile/test helper evaluations counted again in their own columns)
def edSection(work: os.Path): Vector[String] =
  val runs = os.list(work).filter(os.isDir).sortBy(_.last).toVector.flatMap { d =>
    if os.exists(d / "run.json") && os.exists(d / "score.json") then
      for run <- parseJson(os.read(d / "run.json")); sc <- parseJson(os.read(d / "score.json")); v <- run.getStr("variant").filter(isEdArm) yield (v, sc)
    else None
  }
  def hidden(sc: ujson.Value): (Double, String) =
    val rs = sc("correctness").get("hiddenSpecs").flatMap(_.get("results")).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val ok = rs.count(_.get("pass").flatMap(_.boolOpt).contains(true))
    val last = rs.lastOption.flatMap(_.get("counts"))
    val tasks = sc("correctness").get("hiddenSpecs").flatMap(_.get("perTask")).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val perTask = if tasks.isEmpty then "" else " tasks " + tasks.map(t => if t.get("pass").flatMap(_.boolOpt).contains(true) then "ok" else "FAIL").mkString("/")
    (ok.toDouble, s"$ok/${rs.size}$perTask (all-tests failed ${last.flatMap(_.getNum("failed")).fold("?")(_.toInt.toString)} of ${last.flatMap(_.getNum("total")).fold("?")(_.toInt.toString)})")
  def cols(sc: ujson.Value): Vector[Double] =
    val t = sc("typed")
    def m(k: String) = t.get("mdBuild").flatMap(_.getNum(k)).getOrElse(0.0)
    def c(k: String) = t.getNum(k).getOrElse(0.0)
    Vector(sc("cost")("ledgerCostUSD").num, c("parentRequests"), c("parentOutputTokens"), c("parentMaxContext") / 1000, m("replEvalChars"), m("readScalaChars"), m("mdChars"), m("bashMillChars"), m("buildEvalChars"),
      m("verifyRuns"), m("millInvocations"), m("editCalls"), hidden(sc)._1, sc("wallSeconds").num,
      c("requestsOver100K"), c("promptTokensOver100K") / 1000, c("compactions"))
  val head = "| arm | rep | cost | parent req | out tok | peak ctx K | REPL chars | Read .scala chars | md chars (Read/grep/helpers) | Bash mill chars | compile/test helper chars | verify runs | mill invocations | edits | hidden pass | wall s | valid | req >100K | prompt tok >100K (K) | compactions |\n|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|---|---:|---:|---:|"
  def row(a: String, r: String, v: Vector[Double], hid: String, valid: String) =
    f"| $a | $r | ${v(0)}%.3f | ${v(1)}%.1f | ${v(2)}%.0f | ${v(3)}%.0f | ${v(4)}%.0f | ${v(5)}%.0f | ${v(6)}%.0f | ${v(7)}%.0f | ${v(8)}%.0f | ${v(9)}%.1f | ${v(10)}%.1f | ${v(11)}%.1f | $hid | ${v(13)}%.0f | $valid | ${v(14)}%.1f | ${v(15)}%.0f | ${v(16)}%.1f |"
  if runs.isEmpty then Vector.empty
  else
    val per = runs.sortBy((v, sc) => (v, sc("rep").num)).map((v, sc) => row(v, sc("rep").num.toInt.toString, cols(sc), hidden(sc)._2, sc("valid").bool.toString))
    val means = runs.groupBy(_._1).toVector.sortBy(_._1).map { (v, g) =>
      val cs = g.map((_, sc) => cols(sc)); val avg = cs.transpose.map(x => mean(x))
      row(v, s"mean of ${g.size}", avg.toVector, f"${avg(12)}%.2f", "")
    }
    Vector("", "task1/task123 editing arms (ED-old, ED-new, ED-split, ED-compact)", head) ++ per ++ means

// hidden-check: runs the task123 hidden specs (the scoring code path) on a prepared checkout of StartCommit. mode none: nothing applied, every task must fail;
// mode gold: the ImplCommit tree is laid over the checkout first, every task must pass. The plan's tasks are one squashed commit, so gold also carries task 4's View/Page changes.
def overlayGold(repo: os.Path, work: os.Path, gold: Boolean): R[Unit] =
  if !gold then Right(())
  else sh(Seq("git", "-C", TargetRepo.toString, "archive", "--format=tar", "-o", (work / "gold.tar").toString, ImplCommit), work)
    .flatMap(_ => sh(Seq("tar", "-xf", (work / "gold.tar").toString, "-C", repo.toString), work)).map(_ => ())

def cmdHiddenCheck(f: Map[String, String]): R[String] =
  for
    repo <- need(f, "repo").map(os.Path(_, os.pwd))
    work <- need(f, "work").map(os.Path(_, os.pwd))
    mode <- need(f, "mode").filterOrElse(m => m == "gold" || m == "none", "bad --mode (gold|none)")
    _ <- attempt("mkdir")(os.makeDir.all(work))
    _ <- overlayGold(repo, work, mode == "gold")
    h <- hiddenTasks(repo, work, dry = false)
  yield
    val tasks = h.get("perTask").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val rs = h.get("results").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
    val ok = rs.nonEmpty && rs.forall(_.get("pass").flatMap(_.boolOpt).contains(true))
    s"hidden-check mode=$mode: " + (if mode == "gold" then (if ok then "OK all tasks pass" else "UNEXPECTED fail") else (if tasks.exists(_.get("pass").flatMap(_.boolOpt).contains(true)) then "UNEXPECTED pass" else "OK every task fails")) + "\n" +
      rs.map(r => s"  task ${r.getNum("task").map(_.toInt)} ${r.getStr("cmd").getOrElse("?")}: exit=${r.getNum("exit").map(_.toInt)} pass=${r.get("pass").flatMap(_.boolOpt)} total=${r.get("counts").flatMap(_.getNum("total")).map(_.toInt)} failed=${r.get("counts").flatMap(_.getNum("failed")).map(_.toInt)}").mkString("\n")

def cmdTypedReport(f: Map[String, String]): R[String] =
  need(f, "work").map(os.Path(_, os.pwd)).flatMap { work =>
    attempt("typed-report") {
      val rows = os.list(work).filter(os.isDir).sortBy(_.last).toVector.flatMap { d =>
        if os.exists(d / "run.json") && os.exists(d / "score.json") then
          for run <- parseJson(os.read(d / "run.json")); sc <- parseJson(os.read(d / "score.json")); r <- tRowOf(run, sc) yield r
        else None
      }
      val order = Vector("base", "Q", "QS", "QSE", "D", "DM", "QI", "DJ", "QJ", "M")
      def f3(x: Double) = f"$x%.3f"
      def f1(x: Double) = f"$x%.1f"
      val sorted = rows.sortBy(r => (r.set, order.indexOf(r.variant), r.rep))
      val head1 = "| arm | set | rep | cost | wreq | out tok | think~ | cache-write K | maxWP K | bypass | denied | evals | query evals | parent req | parent out tok | parent max ctx K | parent evals | parent eval chars | eval chars | md chars | build chars | mill runs | score | valid | wall s |\n|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|"
      val body1 = sorted.map(r => s"| ${r.variant} | ${r.set} | ${r.rep} | ${f3(r.cost)} | ${r.wreq.toInt} | ${r.out.toInt} | ${r.think.toInt} | ${(r.cw / 1000).toInt} | ${(r.maxWP / 1000).toInt} | ${r.bypass.toInt} | ${r.denied.toInt} | ${r.evals.toInt} | ${r.qEvals.toInt} | ${r.preq.toInt} | ${r.pout.toInt} | ${(r.pctx / 1000).toInt} | ${r.pevals.toInt} | ${r.pchars.toInt} | ${r.evalChars.toInt} | ${r.mdChars.toInt} | ${r.buildChars.toInt} | ${r.mills.toInt} | ${r.pass.toInt}/${r.of.toInt} | ${r.valid} | ${r.wall.toInt} |")
      val groups = for s <- rows.map(_.set).distinct.sorted; v <- order; g = rows.filter(r => r.set == s && r.variant == v); if g.nonEmpty yield (s, v, g)
      val head2 = "| arm | set | n | cost | wreq | out tok | think~ | cache-write K | maxWP K | bypass | denied | evals | query evals | parent req | parent out tok | parent max ctx K | parent evals | parent eval chars | eval chars | md chars | build chars | mill runs | score |\n|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"
      val body2 = groups.map((s, v, g) => s"| ${v} | ${s} | ${g.size} | ${f3(mean(g.map(_.cost)))} | ${f1(mean(g.map(_.wreq)))} | ${mean(g.map(_.out)).toInt} | ${mean(g.map(_.think)).toInt} | ${(mean(g.map(_.cw)) / 1000).toInt} | ${(mean(g.map(_.maxWP)) / 1000).toInt} | ${f1(mean(g.map(_.bypass)))} | ${f1(mean(g.map(_.denied)))} | ${f1(mean(g.map(_.evals)))} | ${f1(mean(g.map(_.qEvals)))} | ${f1(mean(g.map(_.preq)))} | ${mean(g.map(_.pout)).toInt} | ${(mean(g.map(_.pctx)) / 1000).toInt} | ${f1(mean(g.map(_.pevals)))} | ${mean(g.map(_.pchars)).toInt} | ${mean(g.map(_.evalChars)).toInt} | ${mean(g.map(_.mdChars)).toInt} | ${mean(g.map(_.buildChars)).toInt} | ${f1(mean(g.map(_.mills)))} | ${f1(mean(g.map(_.pass)))}/8 |")
      val acc = for
        s <- rows.map(_.set).distinct.sorted
        base = rows.filter(r => r.set == s && r.variant == "base")
        v <- order.drop(1)
        g = rows.filter(r => r.set == s && r.variant == v)
        if base.nonEmpty && g.nonEmpty
      yield
        val dc = mean(g.map(_.cost)) / mean(base.map(_.cost)) - 1
        val ds = mean(g.map(_.pass)) - mean(base.map(_.pass))
        f"${v} on ${s}: cost ${dc * 100}%+.0f%% vs base, score ${ds}%+.2f/8 -> " + (if dc <= -0.25 && ds >= -0.5 then "meets" else "does not meet")
      (Vector("per run", head1) ++ body1 ++ Vector("", "means", head2) ++ body2 ++ Vector("", "acceptance (cost at most base -25%, score not lower than base -0.5/8)") ++ acc ++ edSection(work)).mkString("\n")
    }
  }

val Usage = "usage: bench-run (typed --arm base|Q|QS|QSE|D|DM|QI|DJ|QJ|M --set A|A2|B|DOC --rep n --work dir [--cap-usd 0.12] [--model haiku] [--dry-run] | typed --arm ED-old|ED-new|ED-split|ED-compact [--phase task1|task123] --rep n --work dir [--cap-usd 0.40|0.20] [--dry-run] | hidden-check --repo dir --mode gold|none --work dir | typed-report --work dir | run ... [--steer] [--worker-effort low] [--variant name] [--set A|B] | chain --arm F|P|H --rep n --work dir [--sets A,A2,B] [--cap-phase 0.10] [--model haiku] [--skill-dir dir] [--smoke] [--dry-run] | report --work dir | run --arm B0|T2|T2F|B1 --phase recon|task1|smoke|smoke-recon --rep n --work dir [--cap-usd x] [--model m] [--resume-from dir] [--skill-dir dir] [--dry-run] | matrix --arms B0,T2F,B1 --reps 2,3 --work dir [--phase smoke-recon] [--cap-recon 0.6] [--cap-task1 0.45] [--dry-run] | score --run dir | ledger)"

@main def benchRun(args: String*): Unit =
  val res = args.toList match
    case "run" :: rest => parseFlags(rest).flatMap(cmdRun)
    case "score" :: rest => parseFlags(rest).flatMap(cmdScore)
    case "matrix" :: rest => parseFlags(rest).flatMap(cmdMatrix)
    case "chain" :: rest => parseFlags(rest).flatMap(cmdChain)
    case "report" :: rest => parseFlags(rest).flatMap(cmdReport)
    case "typed" :: rest => parseFlags(rest).flatMap(cmdTyped)
    case "typed-report" :: rest => parseFlags(rest).flatMap(cmdTypedReport)
    case "hidden-check" :: rest => parseFlags(rest).flatMap(cmdHiddenCheck)
    case "ledger" :: _ => cmdLedger
    case _ => Left(Usage)
  res match
    case Left(e) =>
      System.err.println(s"error: $e")
      sys.exit(1)
    case Right(out) => println(out)
