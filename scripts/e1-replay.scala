//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.10
//> using dep com.lihaoyi::ujson:4.4.3

// E1 mechanism replay for docs/benchmark/tiered-agent-protocol.md.
// No LLM. Replays the recon questions (tiered-agent/recon-8de661c.json) through scripted call
// sequences per surface and measures what would enter the caller's context.
//
//   scala-cli run scripts/e1-replay.scala -- <target-root> <out.json> [reps]
//
// Surfaces:
//   mcp-serial  one scala-semantic MCP call per agent turn (bash+MCP baseline)
//   bash-text   one shell command per agent turn (grep / sed / cat; rg is not installed here)
//   repl-chain  Scala chain per question in the persistent bridge (warm, shared helpers)
//   code-mode   modelled: authored JS text from the spec, the same MCP calls as mcp-serial executed
//               inside one script, printed answer = repl-chain's answer (same distilled result)
// Atom alternatives accept 0-based lines too: scala-semantic MCP reports 0-based lines, so coverage measures
// whether a fact is present, not whether its line number is usable as-is (see the results note).
// The in-process index holds one copy of each .semanticdb per Mill output dir; refs() de-duplicates.
// Tokens are estimated as chars / 3.5; ratios between surfaces matter, not absolute counts.

import java.io.{BufferedReader, InputStreamReader}
import scala.util.Try

final case class Call(tool: String, args: ujson.Obj)
final case class Spec(
    id: String,
    depth: String,
    mcp: Vector[Call],
    bash: Vector[String],
    repl: Vector[String],
    codeModeJs: String,
    atoms: Vector[Vector[String]] // alternatives: coverage = best fraction over alternatives
)
final case class Step(authored: Int, returned: Int, ms: Long)
final case class Measure(surface: String, id: String, steps: Vector[Step], coverage: Double, text: String):
  def roundTrips: Int = steps.size
  def authored: Int = steps.map(_.authored).sum
  def returned: Int = steps.map(_.returned).sum
  def ms: Long = steps.map(_.ms).sum

def obj(kv: (String, ujson.Value)*): ujson.Obj = ujson.Obj.from(kv)
def call(tool: String, kv: (String, ujson.Value)*): Call = Call(tool, obj(kv*))
def refs(sym: String): Call = call("find_usages", "symbol" -> sym, "include" -> ujson.Arr("references"), "limit" -> 500)
def outline(uri: String): Call = call("document_outline", "uri" -> uri, "maxDepth" -> 3)
def sym(q: String): Call = call("find_symbol", "query" -> q, "exact" -> true)

val ui = "ui/common/src/graphx/ui/common/"
val helpers = """def defAt(s: String) = semanticIndex.occurrencesOf(s).collectFirst { case (u, o) if o.role.toString == "DEFINITION" => (u, o.range.get.startLine + 1) }
def declLine(s: String) = defAt(s).flatMap((u, l) => corpus.find(_.path == u).flatMap(_.lines.lift(l - 1))).fold("")(_.trim)
def refs(s: String) = semanticIndex.occurrencesOf(s).filter(_._2.role.toString != "DEFINITION").map((u, o) => (u, o.range.get.startLine + 1, o.range.get.startCharacter)).distinct.map((u, l, _) => (u, l))
def isTest(u: String) = u.contains("/test/")
def mainRefs(s: String) = refs(s).filterNot((u, _) => isTest(u)).map((u, l) => s"$u:$l in ${enclosing(u, l).getOrElse("?")}")"""

val specs: Vector[Spec] = Vector(
  Spec("Q1", "d1",
    Vector(sym("Marks"), outline(ui + "Marks.scala")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git 'object Marks\\b' .", "cat " + ui + "Marks.scala"),
    Vector("""semanticIndex.symbols.keysIterator.filter(s => semanticIndex.owner(s) == "graphx/ui/common/Marks." && semanticIndex.isMethod(s)).foreach(s => println(declLine(s)))"""),
    """const o = await mcp.document_outline({uri: (await mcp.find_symbol({query:'Marks',exact:true})).symbols[0].uri, maxDepth:2}); o.outline[0].children.forEach(c => log(c.signature))""",
    Vector(Vector("add(spans: Set[Span], s: Span): Set[Span]", "remove(spans: Set[Span], at: Int): Set[Span]"))),
  Spec("Q2", "d1",
    Vector(sym("Command"), call("class_hierarchy", "symbol" -> "graphx/ui/arhitecture/Command#")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git 'enum Command\\b' .", "cat ui/arhitecture/src/graphx/ui/arhitecture/Commands.scala"),
    Vector("""semanticIndex.symbols.keysIterator.filter(s => semanticIndex.owner(s) == "graphx/ui/arhitecture/Command." && !semanticIndex.isMethod(s)).map(semanticIndex.displayName).toVector.distinct.sorted.foreach(println)"""),
    """const s = (await mcp.find_symbol({query:'Command',exact:true,kind:'CLASS'})).symbols[0].symbol; log((await mcp.class_hierarchy({symbol:s})).knownSubtypes)""",
    Vector(Vector("Ask", "Discard", "Dismiss", "Edit", "Focus", "Highlight", "Mark", "Notice", "Open", "Place", "Redo", "RefreshRelationHandles", "Remove", "SetCamera", "SetFocus", "SetLinks", "SetOutline", "SetSearch", "ToggleCode", "ToggleInline", "Undo", "Unmark"))),
  Spec("Q3", "d2",
    Vector(sym("Span"), call("find_usages", "symbol" -> "graphx/domain/code/arhitecture/Span#", "include" -> ujson.Arr("definitions"), "related" -> ujson.Arr()),
      call("method_signature", "symbol" -> "graphx/domain/code/arhitecture/Span#from."), call("method_signature", "symbol" -> "graphx/domain/code/arhitecture/Span#until.")),
    Vector("sed -n 1,12p " + ui + "Marks.scala", "grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git 'case class Span\\b' ."),
    Vector("""semanticIndex.document("ui/common/src/graphx/ui/common/Marks.scala").get.occurrences.map(_.symbol).filter(_.endsWith("/Span#")).distinct.foreach(s => println(s"$s ${defAt(s).fold("?")((u, l) => s"$u:$l")} ${declLine(s)}"))"""),
    """const sp = (await mcp.find_symbol({query:'Span',exact:true,kind:'CLASS'})).symbols[0].symbol; const d = await mcp.find_usages({symbol:sp,include:['definitions'],related:[]}); log(sp, d.definitions, await mcp.method_signature({symbol:sp+'from.'}), await mcp.method_signature({symbol:sp+'until.'}))""",
    Vector(Vector("Code.scala:6", "from: Int", "until: Int"), Vector("Code.scala:5", "from: Int", "until: Int"))),
  Spec("Q4", "d2",
    Vector(refs("graphx/ui/common/Marks.add()."), refs("graphx/ui/common/Marks.remove()."), outline(ui + "CanvasOps.scala")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git --exclude-dir=test 'Marks\\.(add|remove)' .", "sed -n 40,100p " + ui + "CanvasOps.scala"),
    Vector("""Seq("add", "remove").foreach(m => mainRefs(s"graphx/ui/common/Marks.$m().").foreach(r => println(s"Marks.$m $r")))"""),
    """for (const m of ['add','remove']) for (const loc of (await mcp.find_usages({symbol:'graphx/ui/common/Marks.'+m+'().',include:['references']})).references.filter(u => !u.includes('/test/'))) { const [f,l] = loc.split(':'); log(m, loc, enclosingIn(await mcp.document_outline({uri:f,maxDepth:3}), +l)) }""",
    Vector(Vector("CanvasOps.scala:88", "CanvasOps.scala:91", "transition"), Vector("CanvasOps.scala:87", "CanvasOps.scala:90", "transition"))),
  Spec("Q5", "d5+",
    Vector(sym("RangeMarked"), refs("graphx/ui/arhitecture/UiEvent.RangeMarked."), outline("viewer/details/ws/src/graphx/viewer/details/ws/WsHost.scala"),
      sym("MarkRange"), refs("graphx/ui/arhitecture/Primitive.MarkRange."), outline("ui/details/profile/src/graphx/ui/details/profile/DefaultProfile.scala"),
      outline(ui + "Interpreter.scala"), refs("graphx/ui/arhitecture/Command.Mark."), outline(ui + "CanvasOps.scala"), refs("graphx/ui/common/Marks.add().")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git --exclude-dir=test 'RangeMarked' .", "sed -n 70,100p viewer/details/ws/src/graphx/viewer/details/ws/WsHost.scala",
      "grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git --exclude-dir=test 'MarkRange' .", "sed -n 50,75p ui/details/profile/src/graphx/ui/details/profile/DefaultProfile.scala",
      "grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git --exclude-dir=test 'Command\\.Mark\\b' .", "sed -n 55,100p " + ui + "Interpreter.scala", "sed -n 45,95p " + ui + "CanvasOps.scala"),
    Vector("""Seq("RangeMarked", "MarkRange", "Mark").foreach(n => println(n + ": " + findSymbols(s"^$n$$").map(_.symbol).mkString(", ")))""",
      """Seq("graphx/ui/arhitecture/UiEvent.RangeMarked.", "graphx/ui/arhitecture/Primitive.MarkRange.", "graphx/ui/arhitecture/Command.Mark.", "graphx/ui/common/Marks.add().").foreach(s => println(semanticIndex.displayName(s) + ": " + mainRefs(s).mkString("; ")))"""),
    """for (const n of ['RangeMarked','MarkRange','Mark']) log(n, (await mcp.find_symbol({query:n,exact:true})).symbols.map(s => s.symbol)); for (const s of ['graphx/ui/arhitecture/UiEvent.RangeMarked.','graphx/ui/arhitecture/Primitive.MarkRange.','graphx/ui/arhitecture/Command.Mark.','graphx/ui/common/Marks.add().']) for (const loc of (await mcp.find_usages({symbol:s,include:['references']})).references.filter(u => !u.includes('/test/'))) { const [f,l] = loc.split(':'); log(s, loc, enclosingIn(await mcp.document_outline({uri:f,maxDepth:3}), +l)) }""",
    Vector(Vector("WsHost.scala:90", "make", "DefaultProfile.scala:68", "global", "Interpreter.scala:95", "primitive", "CanvasOps.scala:87", "transition", "CanvasOps.scala:88"),
      Vector("WsHost.scala:89", "make", "DefaultProfile.scala:67", "global", "Interpreter.scala:94", "primitive", "CanvasOps.scala:86", "transition", "CanvasOps.scala:87"))),
  Spec("Q6", "d3",
    Vector(sym("SceneDiff"), refs("graphx/ui/common/SceneDiff.between()."), refs("graphx/ui/common/SceneDiff.apply().")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git 'SceneDiff\\.(between|apply)|SceneDiff\\(' ."),
    Vector("""Seq("between", "apply").foreach { m => val rs = refs(s"graphx/ui/common/SceneDiff.$m()."); println(s"$m main=${rs.filterNot((u, _) => isTest(u))} tests=${rs.map(_._1).filter(isTest).map(_.split('/').last).distinct}") }"""),
    """for (const m of ['between','apply']) { const r = (await mcp.find_usages({symbol:'graphx/ui/common/SceneDiff.'+m+'().',include:['references']})).references; log(m, 'main', r.filter(u => !u.includes('/test/')), 'tests', [...new Set(r.filter(u => u.includes('/test/')).map(u => u.split(':')[0].split('/').pop()))]) }""",
    Vector(Vector("SceneDiffSuite", "SceneGroupSuite"))),
  Spec("Q7", "bulk",
    Vector(sym("Span"), refs("graphx/domain/code/arhitecture/Span#")),
    Vector("grep -rnE --include='*.scala' --exclude-dir=out --exclude-dir=.git '\\bSpan\\b' ."),
    Vector("""refs("graphx/domain/code/arhitecture/Span#").groupBy((u, _) => u.replaceAll("/(test/)?src/.*", "") + (if isTest(u) then " [test]" else " [main]")).view.mapValues(_.size).toVector.sorted.foreach(println)"""),
    """const r = (await mcp.find_usages({symbol:'graphx/domain/code/arhitecture/Span#',include:['references'],limit:500})).references; const c = {}; for (const u of r) { const k = u.replace(/\/(test\/)?src\/.*$/,'') + (u.includes('/test/') ? ' [test]' : ' [main]'); c[k] = (c[k] ?? 0) + 1 } log(c)""",
    Vector(Vector("\"referenceCount\":40"), Vector("(domain/code/arhitecture [main],2)", "(domain/code/common [main],2)", "(ui/arhitecture [main],7)", "(ui/common [main],11)", "(ui/common [test],3)", "(viewer/details/ws [main],10)", "(viewer/details/ws [test],5)"))),
  Spec("Q8", "bulk d5+",
    Vector(sym("DrawMark"), refs("graphx/ui/common/Marks."), refs("graphx/ui/common/SceneDiff."), refs("graphx/ui/common/CanvasOps."), refs("graphx/viewer/arhitecture/DrawMark#")),
    Vector("grep -rlE --include='*.scala' --exclude-dir=out --exclude-dir=.git '\\b(Marks|SceneDiff|CanvasOps|DrawMark)\\b' . | grep /test/"),
    Vector("""Seq("graphx/ui/common/Marks.", "graphx/ui/common/SceneDiff.", "graphx/ui/common/CanvasOps.", "graphx/viewer/arhitecture/DrawMark#").flatMap(refs).map(_._1).filter(isTest).distinct.sorted.foreach(println)"""),
    """const fs = new Set(); for (const s of ['graphx/ui/common/Marks.','graphx/ui/common/SceneDiff.','graphx/ui/common/CanvasOps.','graphx/viewer/arhitecture/DrawMark#']) for (const u of (await mcp.find_usages({symbol:s,include:['references'],limit:500})).references) if (u.includes('/test/')) fs.add(u.split(':')[0]); log([...fs].sort().join('\n'))""",
    Vector.empty) // filled from the gold file
)

// ---- boundary: MCP stdio client ----------------------------------------------------------------
final class Mcp(root: os.Path):
  private val proc = os.proc("scalasemantic-mcp", "serve", root.toString).spawn(cwd = root, stderr = os.Pipe)
  private val in = BufferedReader(InputStreamReader(proc.stdout.wrapped))
  private val ids = Iterator.from(1)
  private def send(m: ujson.Value): Unit = { proc.stdin.writeLine(ujson.write(m)); proc.stdin.flush() }
  private def request(method: String, params: ujson.Value): Either[String, ujson.Value] =
    val id = ids.next()
    send(obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))
    Iterator.continually(in.readLine()).takeWhile(_ != null).map(l => Try(ujson.read(l)).toOption)
      .collectFirst { case Some(j) if j.obj.get("id").exists(_.numOpt.contains(id.toDouble)) => j }
      .toRight(s"no response to $method")
      .flatMap(j => j.obj.get("result").toRight(ujson.write(j)))
  val ready: Either[String, Unit] =
    request("initialize", obj("protocolVersion" -> "2024-11-05", "capabilities" -> obj(), "clientInfo" -> obj("name" -> "e1-replay", "version" -> "1")))
      .map(_ => send(obj("jsonrpc" -> "2.0", "method" -> "notifications/initialized")))
  def tool(c: Call): Either[String, String] =
    request("tools/call", obj("name" -> c.tool, "arguments" -> c.args)).map(r => r("content").arr.flatMap(_.obj.get("text").map(_.str)).mkString("\n"))
  def close(): Unit = proc.destroy()

// ---- boundary: persistent REPL bridge -------------------------------------------------------------
// a fresh named session per run, so the measured chain starts from a known, empty state
final class Bridge(root: os.Path, session: String):
  private val env = Map("SCALA_REPL_ROOT" -> root.toString, "SCALA_REPL_SESSION" -> session)
  private def run(args: String*): (Int, String) =
    val r = os.proc("scala_repl_add" +: args).call(cwd = root, env = env, check = false, stderr = os.Pipe, timeout = 300000L)
    (r.exitCode, r.out.text() + r.err.text())
  val created: (Int, String) = run("new-session", session)
  private def generation: Either[String, String] =
    val (code, out) = run("status")
    val status = if code == 0 then out else run("start")._2
    Try(ujson.read(status.trim.linesIterator.toVector.last)("generation").str).toEither.left.map(e => s"bridge: $e: $status")
  // strips the bridge's trailing JSON status line
  private def body(out: String): String = out.linesIterator.toVector.filterNot(l => l.startsWith("{\"session\"") || l.startsWith("{\"ok\"")).mkString("\n")
  private def evalWith(mode: Vector[String], code: String): Either[String, String] =
    generation.flatMap(g => run((mode.head +: "--generation" +: g +: mode.tail) ++ Vector("--", code)*) match
      case (0, out) => Right(body(out))
      case (_, out) => Left(out))
  def setup(code: String): Either[String, String] = evalWith(Vector("init", "--publish", "refs"), code)
  def eval(code: String): Either[String, String] = evalWith(Vector("continue", "--require", "refs"), code)

// ---- pure scoring ------------------------------------------------------------------------------
def tokens(chars: Int): Double = chars / 3.5
def coverage(text: String, atoms: Vector[Vector[String]]): Double =
  if atoms.isEmpty then 1.0 else atoms.map(alt => alt.count(a => text.contains(a)).toDouble / alt.size).max

final case class Prices(cacheRead: Double, cacheWrite5m: Double, output: Double)
val sonnet = Prices(0.10e-6, 2.50e-6, 10e-6)
// one question's cost for the caller: each round trip re-reads the context and costs a little output;
// authored text is output; returned text is written to cache once and re-read for the rest of the session
def cost(m: Measure, ctx: Int, remainingTurns: Int, perTurnOut: Int, p: Prices): Double =
  m.roundTrips * (ctx * p.cacheRead + perTurnOut * p.output) +
    tokens(m.authored) * p.output +
    tokens(m.returned) * (p.cacheWrite5m + remainingTurns * p.cacheRead)

def timed[A](f: => A): (A, Long) =
  val t = System.nanoTime()
  val a = f
  (a, (System.nanoTime() - t) / 1000000)

def text(r: Either[String, String]): String = r.fold(e => s"ERROR: $e", identity)

// ---- main ----------------------------------------------------------------------------------------
@main def e1Replay(target: String, out: String, reps: Int = 3): Unit =
  val root = os.Path(target, os.pwd)
  val gold = ujson.read(os.read(os.pwd / "docs" / "benchmark" / "tiered-agent" / "recon-8de661c.json"))
  val q8Atoms = gold("questions").arr.find(_("id").str == "Q8").map(_("gold").arr.map(_.str).toVector).getOrElse(Vector.empty)
  val all = specs.map(s => if s.id == "Q8" then s.copy(atoms = Vector(q8Atoms)) else s)
  val mcp = Mcp(root)
  val bridge = Bridge(root, s"e1-${System.currentTimeMillis()}")
  val result = for
    _ <- mcp.ready
    timedSetup = timed(bridge.setup(helpers))
    setupOut <- timedSetup._1.map(o => s"setup ${timedSetup._2} ms (index load + helpers): $o")
  yield
    val runs = (1 to reps).toVector.flatMap { rep =>
      all.flatMap { s =>
        val ms = s.mcp.map(c => timed(mcp.tool(c)) match
          case (r, t) => (Step(ujson.write(c.args).length + c.tool.length, text(r).length, t), text(r)))
        val bs = s.bash.map(cmd => timed(os.proc("bash", "-c", cmd).call(cwd = root, check = false, stderr = os.Pipe).out.text()) match
          case (r, t) => (Step(cmd.length, r.length, t), r))
        val rs = s.repl.map(code => timed(bridge.eval(code)) match
          case (r, t) => (Step(code.length, text(r).length, t), text(r)))
        val replText = rs.map(_._2).mkString("\n")
        val mSerial = Measure("mcp-serial", s.id, ms.map(_._1), coverage(ms.map(_._2).mkString("\n"), s.atoms), "")
        val mBash = Measure("bash-text", s.id, bs.map(_._1), coverage(bs.map(_._2).mkString("\n"), s.atoms), "")
        val mRepl = Measure("repl-chain", s.id, rs.map(_._1), coverage(replText, s.atoms), replText)
        val mCode = Measure("code-mode", s.id,
          Vector(Step(s.codeModeJs.length, rs.map(_._1.returned).sum, ms.map(_._1.ms).sum)), mRepl.coverage, "")
        Vector(mSerial, mBash, mRepl, mCode).map(m => (rep, s.depth, m))
      }
    }
    (setupOut, runs)
  mcp.close()
  result match
    case Left(err) =>
      System.err.println(s"E1 failed: $err")
      sys.exit(1)
    case Right((setupOut, runs)) =>
      val scenarios = Vector((50000, 0), (50000, 20), (150000, 100))
      val rows = runs.groupBy((_, _, m) => (m.id, m.surface)).toVector.sortBy(_._1).map { case ((id, surface), xs) =>
        val m = xs.head._3
        val msMedian = xs.map(_._3.ms).sorted.apply(xs.size / 2)
        obj("q" -> id, "depth" -> xs.head._2, "surface" -> surface, "roundTrips" -> m.roundTrips,
          "authoredChars" -> m.authored, "returnedChars" -> m.returned, "coverage" -> m.coverage, "medianMs" -> msMedian.toDouble,
          "cost" -> ujson.Obj.from(scenarios.map((c, r) => s"ctx${c / 1000}k_rem$r" -> ujson.Num(cost(m, c, r, 150, sonnet)))))
      }
      val replAnswers = runs.filter((rep, _, m) => rep == 1 && m.surface == "repl-chain").map((_, _, m) => obj("q" -> m.id, "answer" -> m.text))
      os.write.over(os.Path(out, os.pwd), ujson.write(obj("target" -> root.toString, "reps" -> reps,
        "setupHelpersChars" -> helpers.length, "setupOutput" -> setupOut, "rows" -> ujson.Arr.from(rows), "replAnswers" -> ujson.Arr.from(replAnswers)), indent = 2), createFolders = true)
      println(f"${"q"}%-4s ${"surface"}%-11s ${"rt"}%3s ${"auth"}%6s ${"ret"}%7s ${"cov"}%5s ${"ms"}%6s ${"$ 50k/0"}%9s ${"$ 50k/20"}%9s ${"$ 150k/100"}%10s")
      rows.foreach { r =>
        val c = r("cost").obj
        println(f"${r("q").str}%-4s ${r("surface").str}%-11s ${r("roundTrips").num.toInt}%3d ${r("authoredChars").num.toInt}%6d ${r("returnedChars").num.toInt}%7d ${r("coverage").num}%5.2f ${r("medianMs").num.toInt}%6d ${c("ctx50k_rem0").num}%9.4f ${c("ctx50k_rem20").num}%9.4f ${c("ctx150k_rem100").num}%10.4f")
      }
