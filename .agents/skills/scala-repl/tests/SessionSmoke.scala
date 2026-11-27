//> using scala 3.8.4
//> using dep com.lihaoyi::os-lib:0.11.5
//> using dep com.lihaoyi::upickle:4.4.3

@main def sessionSmoke(launcherPath: String): Unit =
  val launcher = os.Path(launcherPath, os.pwd)
  val root = os.temp.dir(dir = os.Path("/tmp"), prefix = "repl-smoke-")
  def call(session: String, args: String*) =
    os.proc(Seq("bash", launcher.toString) ++ args)
      .call(cwd = root, env = Map("SCALA_REPL_ROOT" -> root.toString, "SCALA_REPL_SESSION" -> session),
        stderr = os.Pipe, timeout = 90000L, check = false)

  def succeeds(session: String, args: String*) =
    val result = call(session, args*)
    require(result.exitCode == 0, result.out.text() + result.err.text())
    result.out.text().trim

  def rejects(session: String, detail: String, args: String*): Unit =
    val result = call(session, args*)
    require(result.exitCode != 0 && result.err.text().contains(detail),
      s"Expected rejection containing '$detail': ${result.out.text()}${result.err.text()}")

  def generation(session: String): String = ujson.read(succeeds(session, "status"))("generation").str

  val sideEffect = root / "ran"
  val effect = "os.write.over(os.pwd / \"ran\", \"unexpected\")"

  try
    rejects("default", "not running", "continue", "--generation", "stale", "--require", "saved", "--", effect)
    require(!os.exists(root / ".repl-session"), "Continuation started a session implicitly")
    succeeds("default", "start")
    val original = generation("default")
    rejects("default", "Missing required bindings", "continue", "--generation", original, "--require", "missing", "--", effect)
    val initCode = "val saved = 40\nval offset = 2"
    succeeds("default", "init", "--generation", original, "--publish", "saved:Int:kept across calls",
      "--publish", "offset:Int", "--", initCode)
    val bindings = ujson.read(succeeds("default", "status"))("bindings").arr.toVector
    require(bindings.map(_("name").str) == Vector("saved", "offset"))
    require(bindings.head("purpose").str == "kept across calls")
    rejects("default", "already initialized", "init", "--generation", original, "--publish", "again", "--", effect)
    require(succeeds("default", "continue", "--generation", original, "--require", "saved",
      "--require", "offset", "--", "println(saved + offset)") == "42")
    rejects("default", "generation changed", "continue", "--generation", "wrong", "--require", "saved", "--", effect)
    require(!os.exists(sideEffect), "Rejected continuation executed code")
    succeeds("default", "new-session", "fresh")
    require(ujson.read(succeeds("fresh", "status"))("bindings").arr.isEmpty)
    rejects("default", "already exists", "new-session", "fresh")
    require(generation("default") == original)
    rejects("default", "previous definitions are lost", "continue", "--generation", original,
      "--require", "saved", "--", "System.exit(0)")
    val restarted = generation("default")
    require(restarted != original)
    require(ujson.read(succeeds("default", "status"))("bindings").arr.isEmpty)
    rejects("default", "generation changed", "continue", "--generation", original, "--require", "saved", "--", effect)
    require(!os.exists(sideEffect), "Stale continuation executed code after restart")
    println("PASS: guarded reuse, pre-eval rejection, independent session, and restart invalidation")
  finally
    call("default", "stop")
    call("fresh", "stop")
