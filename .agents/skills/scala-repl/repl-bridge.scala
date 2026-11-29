//> using scala 3.8.4
//> using dep org.jetbrains.pty4j:pty4j:0.14.0
//> using dep com.lihaoyi::upickle:4.4.3

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeoutException
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal
import ujson.*

object ReplBridge:
  private val ScalaVersion = sys.env.getOrElse("SCALA_REPL_SCALA_VERSION", "3.8.4")
  private val CoreVersion = sys.env.getOrElse("SCALA_REPL_CORE_VERSION", "0.9.1")
  private val CoreDependency = s"io.github.mercurievv::scalasemantic-core:$CoreVersion"
  private val EvalTimeout = Duration.ofSeconds(sys.env.get("SCALA_REPL_EVAL_TIMEOUT_SECONDS").flatMap(_.toLongOption).getOrElse(60L))

  private def skillDir(root: Path): Path =
    sys.env.get("SCALA_REPL_SKILL_DIR").map(Paths.get(_)).getOrElse(root.resolve(".agents/skills/scala-repl"))
  private val ReadyMarker = "SCALA_REPL_READY"
  private val Prompt = "scala> ".getBytes(StandardCharsets.UTF_8)
  private val PromptQuietPeriod = Duration.ofMillis(200)
  private val MaxRequestBytes = 1024 * 1024

  private final case class SessionPaths(root: Path, directory: Path, socket: Path, log: Path)

  private val SessionName = "[A-Za-z0-9][A-Za-z0-9_-]{0,39}".r
  private val BindingName = "[A-Za-z_][A-Za-z0-9_]*".r

  private def sessionName: String =
    val name = sys.env.getOrElse("SCALA_REPL_SESSION", "default")
    require(SessionName.matches(name), "Session must be 1–40 letters, digits, underscores or hyphens")
    name

  /** The same workspace reached as `/var/folders/...` and as `/private/var/folders/...` must yield one session:
    * macOS's TMPDIR is a symlink, and the `scala_repl_add` launcher resolves it with `cd`/`pwd` while the bridge
    * normalizes only lexically. Canonicalize before deriving the state directory and the socket key.
    */
  private def canonical(root: Path): Path =
    try root.toRealPath()
    catch case NonFatal(_) => root.toAbsolutePath.normalize()

  private def paths(root: Path): SessionPaths =
    val base = canonical(root)
    val directory = base.resolve(".repl-session")
    val stem = if sessionName == "default" then "bridge" else
      val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(sessionName.getBytes(StandardCharsets.UTF_8))
      java.util.HexFormat.of().formatHex(digest, 0, 8)
    // A Unix-domain socket path is capped (~104 bytes on macOS). A deep workspace such as
    // <root>/runs/<task>-<arm>-<rep>/repo/.repl-session/bridge.sock overruns that cap and the daemon dies with
    // "Unix domain path too long", so the socket lives in the system temp dir keyed by a hash of the root.
    // The log and all session state stay in <root>/.repl-session, so they are saved with the workspace.
    val key = java.security.MessageDigest.getInstance("SHA-256")
      .digest((base.toString + "\u0000" + stem).getBytes(StandardCharsets.UTF_8))
    val socket = Paths.get(System.getProperty("java.io.tmpdir"),
      s"sr-${java.util.HexFormat.of().formatHex(key, 0, 10)}.sock")
    SessionPaths(root, directory, socket, directory.resolve(s"$stem.log"))

  private def privatePermissions(path: Path, permissions: Set[PosixFilePermission]): Unit =
    try Files.setPosixFilePermissions(path, permissions.asJava)
    catch
      case _: UnsupportedOperationException => ()

  private def ensurePrivateDirectory(path: Path): Unit =
    Files.createDirectories(path)
    privatePermissions(
      path,
      Set(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
      )
    )

  private def removeStaleSocket(path: Path): Unit =
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val attributes = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if Files.isSymbolicLink(path) || !attributes.isOther then
        throw new RuntimeException(s"Refusing to replace non-socket path: $path")
      Files.delete(path)

  private def readLine(input: InputStream): String =
    val bytes = new ByteArrayOutputStream()
    var next = input.read()
    while next != -1 && next != '\n' do
      if bytes.size() >= MaxRequestBytes then
        throw new RuntimeException("Empty or oversized bridge request")
      bytes.write(next)
      next = input.read()
    if next == -1 && bytes.size() == 0 then
      throw new RuntimeException("Bridge connection closed before sending a request")
    bytes.toString(StandardCharsets.UTF_8)

  private def writeJson(channel: SocketChannel, value: Value): Unit =
    val bytes = (ujson.write(value) + "\n").getBytes(StandardCharsets.UTF_8)
    val buffer = ByteBuffer.wrap(bytes)
    while buffer.hasRemaining do channel.write(buffer)

  private def request(socketPath: Path, value: Value): Obj =
    val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
    try
      channel.configureBlocking(true)
      channel.connect(UnixDomainSocketAddress.of(socketPath))
      writeJson(channel, value)
      val response = ujson.read(readLine(Channels.newInputStream(channel)))
      response match
        case obj: Obj => obj
        case _ => throw new RuntimeException("REPL bridge returned an invalid response")
    finally channel.close()

  private def start(root: Path, fresh: Boolean = false): Unit =
    val session = paths(root)
    ensurePrivateDirectory(session.directory)
    val lockPath = session.log.resolveSibling(session.log.getFileName.toString + ".lock")
    val channel = java.nio.channels.FileChannel.open(lockPath,
      java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)
    try
      val lock = channel.lock()
      try startLocked(root, session, fresh)
      finally lock.release()
    finally channel.close()

  private def startLocked(root: Path, session: SessionPaths, fresh: Boolean): Unit =
    if Files.exists(session.socket, LinkOption.NOFOLLOW_LINKS) then
      try
        val result = request(session.socket, Obj("op" -> Str("status")))
        if result.obj.get("ok").contains(Bool(true)) then
          if fresh then throw new IllegalArgumentException(s"Session already exists: $sessionName")
          println(ujson.write(result))
          return
      catch
        case _: java.io.IOException => removeStaleSocket(session.socket)

    val command = Seq(
      "scala-cli",
      "run",
      skillDir(root).resolve("repl-bridge.scala").toString,
      "--",
      "--root",
      root.toString,
      "serve"
    )
    val process =
      new ProcessBuilder(command*)
        .directory(root.toFile)
        .redirectInput(new java.io.File("/dev/null"))
        .redirectOutput(ProcessBuilder.Redirect.appendTo(session.log.toFile))
        .redirectErrorStream(true)
        .start()

    val deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos
    while System.nanoTime() < deadline do
      if !process.isAlive then
        throw new RuntimeException(s"REPL bridge exited during startup:\n${readLog(session.log)}")
      try
        val result = request(session.socket, Obj("op" -> Str("status")))
        if result.obj.get("ok").contains(Bool(true)) then
          println(ujson.write(result))
          return
      catch case NonFatal(_) => Thread.sleep(250)
    throw new RuntimeException(s"Timed out starting REPL bridge:\n${readLog(session.log)}")

  private def readLog(path: Path): String =
    if Files.exists(path) then Files.readString(path) else ""

  private def cleanOutput(output: Array[Byte], sentCode: String): String =
    val text = new String(output, StandardCharsets.UTF_8)
      .replaceAll("\u001B\\[[0-?]*[ -/]*[@-~]", "")
      .replace("\r", "")
      .replace(sentCode, "")
    text
      .split("\n")
      .filterNot(_.trim == "scala>")
      .mkString("\n")
      .trim

  private final class Repl(root: Path):
    private val lock = new Object
    private val output = ArrayBuffer.empty[Byte]
    private var lastOutputAt = System.nanoTime()
    private var readFailure: Option[Throwable] = None
    private var process: Option[PtyProcess] = None

    def start(): Unit =
      val environment = System.getenv().asScala.toMap.updated("TERM", "dumb").asJava
      val command = Seq(
        "scala-cli",
        "repl",
        "--scala",
        ScalaVersion,
        "--dep",
        CoreDependency,
        "--dep",
        "com.lihaoyi::os-lib:0.11.5",
        "--dep",
        "io.circe::circe-parser:0.14.14",
        "--dep",
        "io.circe::circe-generic:0.14.14",
        skillDir(root).resolve("markdown-navigation.scala").toString,
        "--repl-init-script-file",
        skillDir(root).resolve("repl-init.scala").toString
      )
      val child =
        new PtyProcessBuilder()
          .setCommand(command.toArray)
          .setEnvironment(environment)
          .setDirectory(root.toString)
          .start()
      process = Some(child)
      val reader = new Thread(() => readOutput(child), "scala-repl-output")
      reader.setDaemon(true)
      reader.start()
      readUntil(ReadyMarker.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(180))
      readPrompt(Duration.ofSeconds(60))

    private def readOutput(child: PtyProcess): Unit =
      def current = process.exists(_ eq child)
      try
        val input = child.getInputStream
        val chunk = new Array[Byte](8192)
        var count = input.read(chunk)
        while count != -1 do
          lock.synchronized {
            if current then
              output ++= chunk.take(count)
              lastOutputAt = System.nanoTime()
              lock.notifyAll()
          }
          count = input.read(chunk)
        lock.synchronized {
          if current then
            readFailure = Some(new RuntimeException("Scala REPL closed its terminal"))
            lock.notifyAll()
        }
      catch
        case NonFatal(error) =>
          lock.synchronized {
            if current then
              readFailure = Some(error)
              lock.notifyAll()
          }

    def isAlive: Boolean = process.exists(_.isAlive) && readFailure.isEmpty

    def restart(): Unit =
      stop()
      lock.synchronized {
        output.clear()
        readFailure = None
        lastOutputAt = System.nanoTime()
      }
      start()

    private def failureOrNone(): Option[Throwable] =
      readFailure.orElse(
        process.filterNot(_.isAlive).map(_ => new RuntimeException("Scala REPL exited unexpectedly"))
      )

    private def find(marker: Array[Byte]): Int =
      if marker.isEmpty then 0
      else if output.length < marker.length then -1
      else
        (0 to output.length - marker.length)
          .find(index => marker.indices.forall(offset => output(index + offset) == marker(offset)))
          .getOrElse(-1)

    private def take(count: Int): Array[Byte] =
      val result = output.take(count).toArray
      output.remove(0, count)
      result

    private def recentOutput: String =
      new String(output.takeRight(500).toArray, StandardCharsets.UTF_8)

    private def awaitChange(deadline: Long, extraWaitNanos: Long = Long.MaxValue): Unit =
      val remaining = deadline - System.nanoTime()
      if remaining <= 0 then throw new TimeoutException("Timed out waiting for Scala REPL output")
      val waitNanos = math.min(remaining, extraWaitNanos)
      val waitMillis = math.max(1L, waitNanos / 1_000_000L)
      lock.wait(waitMillis)

    private def readUntil(marker: Array[Byte], timeout: Duration): Array[Byte] =
      val deadline = System.nanoTime() + timeout.toNanos
      lock.synchronized {
        while true do
          val markerAt = find(marker)
          if markerAt >= 0 then return take(markerAt + marker.length)
          failureOrNone().foreach(error =>
            throw new RuntimeException(s"Scala REPL exited unexpectedly: ${recentOutput}", error)
          )
          try awaitChange(deadline)
          catch
            case _: TimeoutException =>
              throw new TimeoutException(s"Timed out waiting for Scala REPL output; recent PTY data: ${recentOutput}")
        Array.emptyByteArray
      }

    private def hasPromptAtEnd: Boolean =
      output.length >= Prompt.length &&
        Prompt.indices.forall(index => output(output.length - Prompt.length + index) == Prompt(index))

    private def readPrompt(timeout: Duration): Array[Byte] =
      val deadline = System.nanoTime() + timeout.toNanos
      lock.synchronized {
        while true do
          val quietRemaining = PromptQuietPeriod.toNanos - (System.nanoTime() - lastOutputAt)
          if hasPromptAtEnd && quietRemaining <= 0 then return take(output.length)
          failureOrNone().foreach(error =>
            throw new RuntimeException(s"Scala REPL exited unexpectedly: ${recentOutput}", error)
          )
          try awaitChange(deadline, if hasPromptAtEnd then quietRemaining else Long.MaxValue)
          catch
            case _: TimeoutException =>
              throw new TimeoutException(s"Timed out waiting for Scala REPL prompt; recent PTY data: ${recentOutput}")
        Array.emptyByteArray
      }

    def evaluate(code: String): String =
      if code.trim.isEmpty then throw new IllegalArgumentException("Provide a Scala expression or statement")
      val child = process.getOrElse(throw new RuntimeException("Scala REPL is not running"))
      val input = child.getOutputStream
      def submit(submittedCode: String): Array[Byte] =
        input.write((submittedCode + "\r").getBytes(StandardCharsets.UTF_8))
        input.flush()
        readPrompt(EvalTimeout)
      def synchronize(): Unit =
        val nonce = java.util.UUID.randomUUID().toString.replace("-", "")
        val marker = s"SCALA_REPL_DONE_$nonce"
        val markerCommand = s"""println("$marker")"""
        input.write((markerCommand + "\r").getBytes(StandardCharsets.UTF_8))
        input.flush()
        readUntil(marker.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(30))
        readPrompt(Duration.ofSeconds(30))
      val normalizedCode = code.replace("\r\n", "\n").replace("\r", "\n")
      if normalizedCode.trim.startsWith(":") && !normalizedCode.contains("\n") then
        val result = submit(normalizedCode)
        synchronize()
        cleanOutput(result, normalizedCode)
      else
        val outputMarker = s"SCALA_REPL_OUTPUT_${java.util.UUID.randomUUID().toString.replace("-", "")}"
        val sourceFile = Files.createTempFile(root.resolve(".repl-session"), "eval-", ".scala")
        try
          val separator = if normalizedCode.endsWith("\n") then "" else "\n"
          Files.writeString(
            sourceFile,
            s"""$normalizedCode${separator}println("$outputMarker")\n""",
            StandardCharsets.UTF_8
          )
          val submittedCode = s":load .repl-session/${sourceFile.getFileName}"
          val result = submit(submittedCode)
          synchronize()
          val output = cleanOutput(result, submittedCode)
          val markerIndex = output.indexOf(outputMarker)
          if markerIndex < 0 then
            val details =
              if output.nonEmpty then output
              else "Scala REPL evaluation failed before its completion marker was printed"
            throw new RuntimeException(s"Scala REPL evaluation failed:\n$details")
          output.substring(0, markerIndex).trim
        finally Files.deleteIfExists(sourceFile)

    def stop(): Unit =
      process.foreach { child =>
        child.destroy()
        if !child.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) then
          child.destroyForcibly()
          child.waitFor()
      }
      process = None

  private def serve(root: Path): Unit =
    val session = paths(root)
    ensurePrivateDirectory(session.directory)
    removeStaleSocket(session.socket)
    val repl = new Repl(root)
    val state = new SessionState
    var server: ServerSocketChannel = null
    try
      repl.start()
      server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      server.bind(UnixDomainSocketAddress.of(session.socket))
      privatePermissions(
        session.socket,
        Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
      )
      var stopping = false
      while !stopping do
        val channel = server.accept()
        try
          val input = Channels.newInputStream(channel)
          val response =
            try
              val requestValue = ujson.read(readLine(input))
              handleRequest(repl, state, requestValue) match
                case (value, shouldStop) =>
                  stopping = shouldStop
                  value
            catch
              case NonFatal(error) =>
                state.response("ok" -> Bool(false), "error" -> Str(Option(error.getMessage).getOrElse(error.toString)))
          writeJson(channel, response)
        finally channel.close()
    finally
      repl.stop()
      if server != null then server.close()
      Files.deleteIfExists(session.socket)

  private final case class Binding(name: String, scalaType: String, purpose: String):
    def json: Obj = Obj("name" -> name, "type" -> scalaType, "purpose" -> purpose)

  private def parseBinding(raw: String): Binding =
    val fields = raw.split(":", 3)
    val name = fields.head.trim
    require(BindingName.matches(name) && name != "_", s"Invalid binding name: $name")
    Binding(name, fields.lift(1).getOrElse("").trim, fields.lift(2).getOrElse("").trim)

  private final class SessionState:
    private var token = UUID.randomUUID().toString
    private var registered = Vector.empty[Binding]
    def generation: String = token
    def bindings: Vector[Binding] = registered
    def publish(values: Vector[Binding]): Unit = registered = registered ++ values
    def loseBindings(): Unit =
      token = UUID.randomUUID().toString
      registered = Vector.empty
    def response(fields: (String, Value)*): Obj =
      Obj.from(fields ++ Seq("session" -> Str(sessionName), "generation" -> Str(token),
        "bindings" -> Arr.from(registered.map(_.json))))

  /** A direct read of a Scala source is the thin-print pattern this bridge exists to replace: in one measured run
    * 22 of 45 evaluations read a .scala file by hand, so a whole file or a guessed line range arrived in pieces at
    * one turn per piece. Narrow with the SemanticDB index that is already loaded instead.
    */
  private def scalaReadRefusal(code: String): Option[String] =
    val body = code.linesIterator.filterNot(_.trim.startsWith("//")).mkString("\n")
    val namesScala = """\.sc(ala)?\b""".r.findFirstIn(body).isDefined
    val readsDirectly = """\b(os\.read\w*|os\.walk|os\.list|show|srcs|corpus)\b""".r.findFirstIn(body).isDefined
    if namesScala && readsDirectly then
      Some(
        """Reading a .scala source directly is disabled in this configuration.
          |
          |The project's SemanticDB index answers the same question without the whole file:
          |  brief("regex")         every matching declaration: definition file:line, source line, owner, uses=
          |  bodyOf("Owner.name")   the source of that one declaration, numbered and cut at its end
          |  usagesOf("regex")      call sites of the matching symbols
          |  findSymbols("regex")   the raw SymbolInformation for the matching symbols
          |
          |Start with brief("..."), then bodyOf("Owner.name") for the declaration you chose, and ask one wide
          |question rather than several thin ones: an extra evaluation costs about as much as a whole file.
          |Non-Scala files (docs, build files, .tsv instructions) stay readable with os.read and searchText.""".stripMargin)
    else None

  private def guardedEval(repl: Repl, state: SessionState, operation: String, req: Obj): Obj =
    val generation = req("generation").str
    require(generation == state.generation, "Session generation changed. Run status and inspect surviving bindings.")
    val code = req("code").str
    require(code.trim.nonEmpty, "Provide Scala code")
    require(!code.trim.startsWith(":"), "REPL meta commands are unavailable in guarded evaluations")
    scalaReadRefusal(code).foreach(message => require(false, message))
    val needed = req("required").arr.map(_.str).toVector
    val published = req("publish").arr.map(v => parseBinding(v.str)).toVector
    val existing = state.bindings.map(_.name).toSet
    if operation == "init" then
      require(existing.isEmpty, "Session already initialized. Use continue or start a separate named session.")
      require(needed.isEmpty && published.nonEmpty, "init requires at least one --publish and no --require")
    else
      require(needed.nonEmpty, "continue requires at least one --require")
      val missing = needed.distinct.filterNot(existing)
      require(missing.isEmpty, s"Missing required bindings: ${missing.mkString(", ")}")
    val names = published.map(_.name)
    require(names.distinct == names && !names.exists(existing), "Published binding names must be new and unique")
    try
      val output = repl.evaluate(code)
      if published.nonEmpty then
        val probe = published.map(binding => s"val _ = () => `${binding.name}`").mkString("\n")
        repl.evaluate(probe)
        state.publish(published)
      state.response("ok" -> Bool(true), "output" -> Str(output))
    catch
      case NonFatal(error) if !repl.isAlive || error.isInstanceOf[TimeoutException] =>
        state.loseBindings()
        repl.restart()
        throw new RuntimeException(
          s"${Option(error.getMessage).getOrElse(error.toString)}\nREPL was restarted; previous definitions are lost."
        )

  private def parseEvaluation(operation: String, args: List[String]): Obj =
    def loop(rest: List[String], generation: Option[String], required: Vector[String], publish: Vector[String]): Obj =
      rest match
        case "--generation" :: token :: tail if generation.isEmpty => loop(tail, Some(token), required, publish)
        case "--require" :: name :: tail => loop(tail, generation, required :+ name, publish)
        case "--publish" :: binding :: tail => loop(tail, generation, required, publish :+ binding)
        case "--" :: tail =>
          require(tail.size == 1, "Provide one Scala argument or a quoted heredoc after --")
          Obj("op" -> operation, "generation" -> generation.getOrElse(
            throw new IllegalArgumentException("--generation is required")
          ), "required" -> Arr.from(required.map(Str(_))), "publish" -> Arr.from(publish.map(Str(_))),
            "code" -> tail.head)
        case _ => throw new IllegalArgumentException(s"$operation requires --generation and code after --")
    loop(args, None, Vector.empty, Vector.empty)

  private def handleRequest(repl: Repl, state: SessionState, value: Value): (Obj, Boolean) =
    val requestObject = value match
      case obj: Obj => obj
      case _ => throw new IllegalArgumentException("Request must be a JSON object")
    requestObject.value.get("op") match
      case Some(Str("status")) =>
        state.response("ok" -> Bool(true), "pid" -> Str(ProcessHandle.current().pid().toString)) -> false
      case Some(Str(operation @ ("init" | "continue"))) =>
        guardedEval(repl, state, operation, requestObject) -> false
      case Some(Str("eval")) =>
        throw new IllegalArgumentException("Use init or continue with the current generation")
      case Some(Str("stop")) =>
        state.response("ok" -> Bool(true), "stopping" -> Bool(true)) -> true
      case Some(Str(operation)) => throw new IllegalArgumentException(s"Unknown operation: $operation")
      case _ => throw new IllegalArgumentException("Request requires a string field named 'op'")

  private def sendRequest(root: Path, value: Value): Obj =
    val session = paths(root)
    val response =
      try request(session.socket, value)
      catch
        case error: java.io.IOException =>
          throw new RuntimeException(s"REPL bridge is not running for $root: ${error.getMessage}", error)
    if !response.obj.get("ok").contains(Bool(true)) then
      val detail = response.obj.get("error").map(_.str).getOrElse("REPL bridge request failed")
      val generation = response.obj.get("generation").map(g => s"\nCurrent generation: ${g.str}").getOrElse("")
      throw new RuntimeException(detail + generation)
    response

  private def parseArgs(args: Array[String]): (Path, String, List[String]) =
    val root = args.toList match
      case "--root" :: value :: _ => Paths.get(value).toAbsolutePath.normalize()
      case _ => Paths.get(".").toAbsolutePath.normalize()
    val remaining = args.toList match
      case "--root" :: _ :: tail => tail
      case other => other
    remaining match
      case command :: tail => (root, command, tail)
      case Nil => throw new IllegalArgumentException("Expected start, status, eval, stop, or serve")

  def run(args: Array[String]): Unit =
    try
      val (root, command, rest) = parseArgs(args)
      command match
        case "start" =>
          if rest.nonEmpty then throw new IllegalArgumentException("start takes no additional arguments")
          start(root)
        case "status" =>
          if rest.nonEmpty then throw new IllegalArgumentException("status takes no additional arguments")
          val result = sendRequest(root, Obj("op" -> Str("status")))
          println(ujson.write(result))
        case "new-session" =>
          require(rest.isEmpty, "new-session takes its name from SCALA_REPL_SESSION")
          require(sessionName != "default", "Choose a distinct name for the new session")
          start(root, fresh = true)
        case operation @ ("init" | "continue") =>
          val request = parseEvaluation(operation, rest)
          val result = sendRequest(root, request)
          println(result("output").str)
          System.err.println(ujson.write(Obj(
            "session" -> result("session"),
            "generation" -> result("generation"),
            "bindings" -> result("bindings")
          )))
        case "stop" =>
          if rest.nonEmpty then throw new IllegalArgumentException("stop takes no additional arguments")
          sendRequest(root, Obj("op" -> Str("stop")))
          println("REPL stopped")
        case "serve" =>
          if rest.nonEmpty then throw new IllegalArgumentException("serve takes no additional arguments")
          serve(root)
        case other => throw new IllegalArgumentException(s"Unknown command: $other")
    catch
      case NonFatal(error) =>
        System.err.println(s"scala-repl-bridge: ${Option(error.getMessage).getOrElse(error.toString)}")
        System.exit(1)

@main def replBridgeMain(args: String*): Unit =
  ReplBridge.run(args.toArray)
