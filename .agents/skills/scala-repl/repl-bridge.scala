//> using scala 3.8.4
//> using dep org.jetbrains.pty4j:pty4j:0.14.0
//> using dep com.lihaoyi::upickle:4.4.3
//> using file error-hints.scala
//> using file knowledge.scala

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
  // the Analyzer behind queries.scala (findUsages, findSymbol, classHierarchy, methodOrTermSignature); same version as core
  private val AnalysisDependency = s"io.github.mercurievv::scalasemantic-analysis:$CoreVersion"
  // 1.8.0: the newest release whose TASTy reader accepts Scala 3.8 output (1.9+ is built with Scala 3.10, TASTy 28.10)
  private val TastyQueryDependency = "ch.epfl.scala::tasty-query:1.8.0"
  private val EvalTimeout = Duration.ofSeconds(sys.env.get("SCALA_REPL_EVAL_TIMEOUT_SECONDS").flatMap(_.toLongOption).getOrElse(60L))

  private def skillDir(root: Path): Path =
    sys.env.get("SCALA_REPL_SKILL_DIR").map(Paths.get(_)).getOrElse(root.resolve(".agents/skills/scala-repl"))
  private val ReadyMarker = "SCALA_REPL_READY"
  private val Prompt = "scala> ".getBytes(StandardCharsets.UTF_8)
  private val PromptQuietPeriod = Duration.ofMillis(200)
  private val MaxRequestBytes = 1024 * 1024

  /** definitions: this session's record of evaluated top-level definitions (what saveHelper copies from);
    * helperReport: what the last REPL start did with the saved helpers. helpers.scala and notes.jsonl are shared by all
    * sessions of the root and live next to them in directory. */
  private final case class SessionPaths(root: Path, directory: Path, socket: Path, log: Path, definitions: Path, helperReport: Path, evals: Path)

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
    SessionPaths(root, directory, socket, directory.resolve(s"$stem.log"),
      directory.resolve(s"$stem.defs.scala"), directory.resolve(s"$stem.helper-load.tsv"), directory.resolve(s"$stem.evals"))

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
      val session = paths(root)
      // the REPL's saveHelper / helpers / note / notes find the session state through these
      val environment = System.getenv().asScala.toMap.updated("TERM", "dumb")
        .updated("SCALA_REPL_STATE_DIR", session.directory.toString)
        .updated("SCALA_REPL_DEFS_FILE", session.definitions.toString)
        .updated("SCALA_REPL_HELPER_REPORT", session.helperReport.toString).asJava
      val command = Seq(
        "scala-cli",
        "repl",
        "--scala",
        ScalaVersion,
        "--dep",
        CoreDependency,
        "--dep",
        AnalysisDependency,
        "--dep",
        "com.lihaoyi::os-lib:0.11.5",
        "--dep",
        "io.circe::circe-parser:0.14.14",
        "--dep",
        "io.circe::circe-generic:0.14.14",
        "--dep",
        TastyQueryDependency,
        skillDir(root).resolve("markdown-navigation.scala").toString,
        skillDir(root).resolve("describe.scala").toString,
        skillDir(root).resolve("library-types.scala").toString,
        skillDir(root).resolve("extensions.scala").toString,
        skillDir(root).resolve("knowledge.scala").toString,
        skillDir(root).resolve("notes.scala").toString,
        skillDir(root).resolve("queries.scala").toString,
        skillDir(root).resolve("mdbuild.scala").toString,
        "--repl-init-script-file",
        skillDir(root).resolve("repl-init.scala").toString
      )
      // Compiled project classes (a directory or jar), so the REPL can call the types SemanticDB describes.
      val extraClasspath = sys.env.get("SCALA_REPL_EXTRA_CLASSPATH").toSeq
        .flatMap(_.split(java.io.File.pathSeparator).toSeq).filter(_.nonEmpty).flatMap(entry => Seq("--extra-jar", entry))
      val child =
        new PtyProcessBuilder()
          .setCommand((command ++ extraClasspath).toArray)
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

    /** The preloaded helper names, for "Not found" suggestions. */
    def initText: String =
      try Files.readString(skillDir(root).resolve("repl-init.scala"))
      catch case NonFatal(_) => ""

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
      loadHelpers(repl, state, session)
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
              handleRequest(repl, state, session, requestValue) match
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
    private var imported = Vector.empty[String]
    private var defined = Vector.empty[Knowledge.Helper]
    private var report = Knowledge.LoadReport(Vector.empty, Vector.empty)
    private var evalSeq = -1
    def generation: String = token
    /** Record the code of an accepted evaluation as <dir>/<n>.scala and return n (1, 2, ...; continues after the highest file already there,
      * so a restarted bridge never overwrites). The worker hands back "eval #n" instead of pasting the code. Best effort: 0 when unwritable. */
    def recordEval(dir: Path, code: String): Int =
      scala.util.Try {
        Files.createDirectories(dir)
        if evalSeq < 0 then
          val existing = scala.util.Using.resource(Files.list(dir))(_.iterator.asScala.toVector)
          evalSeq = existing.flatMap(p => p.getFileName.toString.stripSuffix(".scala").toIntOption).maxOption.getOrElse(0)
        evalSeq += 1
        Files.writeString(dir.resolve(s"$evalSeq.scala"), code, StandardCharsets.UTF_8)
        evalSeq
      }.getOrElse(0)
    def evalCount: Int = math.max(evalSeq, 0)
    /** import lines of the evaluations that succeeded, so Extensions can see what the session imported */
    def imports: Vector[String] = imported
    def addImports(lines: Vector[String]): Unit = imported = (imported ++ lines).distinct
    /** top-level definitions of the evaluations that succeeded (name, source), the source saveHelper copies */
    def definitions: Vector[Knowledge.Helper] = defined
    def setDefinitions(values: Vector[Knowledge.Helper]): Unit = defined = values
    def helperReport: Knowledge.LoadReport = report
    def setHelperReport(value: Knowledge.LoadReport): Unit = report = value
    def helperJson: Obj = Obj(
      "loaded" -> Arr.from(report.loaded.map(Str(_))),
      "skipped" -> Arr.from(report.skipped.map((n, e) => Obj("name" -> n, "error" -> e))))
    def bindings: Vector[Binding] = registered
    def publish(values: Vector[Binding]): Unit = registered = registered ++ values
    def loseBindings(): Unit =
      token = UUID.randomUUID().toString
      registered = Vector.empty
      imported = Vector.empty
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

  /** After a successful evaluation that imported something, tell the REPL (best effort), so describe's extension
    * section covers the imported scope. The probe's output is dropped; a failure leaves the previous import list in place. */
  private def reportImports(repl: Repl, state: SessionState, code: String): Unit =
    val lines = code.linesIterator.map(_.trim).filter(l => l.startsWith("import ") && !l.contains("//")).toVector
    if lines.nonEmpty then
      state.addImports(lines)
      def quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      scala.util.Try(repl.evaluate(s"Extensions.setSessionImports(Vector(${state.imports.map(quoted).mkString(", ")}))"))

  /** Load the saved helpers (helpers.scala, after repl-init) one definition at a time. A definition that no longer
    * compiles is skipped and reported (status, the log, and the helpers() listing); nothing here fails the startup.
    * If the REPL itself dies on one, it is restarted and every helper is reported as not loaded.
    */
  private def loadHelpers(repl: Repl, state: SessionState, session: SessionPaths): Unit =
    val saved = Knowledge.readHelpers(session.directory.resolve("helpers.scala"))
    @scala.annotation.tailrec
    def loop(rest: List[Knowledge.Helper], loaded: Vector[Knowledge.Helper], skipped: Vector[(String, String)]): (Vector[Knowledge.Helper], Vector[(String, String)]) =
      rest match
        case Nil => (loaded, skipped)
        case helper :: tail =>
          scala.util.Try(repl.evaluate(helper.source)) match
            case scala.util.Success(_) => loop(tail, loaded :+ helper, skipped)
            case scala.util.Failure(error) if repl.isAlive && !error.isInstanceOf[TimeoutException] =>
              loop(tail, loaded, skipped :+ (helper.name -> Knowledge.errorLine(Option(error.getMessage).getOrElse(error.toString))))
            case scala.util.Failure(error) =>
              repl.restart()
              (Vector.empty, saved.map(h => h.name -> s"REPL did not survive loading ${helper.name}: ${Knowledge.errorLine(Option(error.getMessage).getOrElse(error.toString))}").toVector)
    val (loaded, skipped) = loop(saved.toList, Vector.empty, Vector.empty)
    state.setHelperReport(Knowledge.LoadReport(loaded.map(_.name), skipped))
    state.setDefinitions(loaded)
    scala.util.Try {
      Knowledge.writeHelpers(session.definitions, loaded)
      Knowledge.writeAtomic(session.helperReport, Knowledge.renderReport(state.helperReport))
    }
    if saved.nonEmpty then
      println(s"helpers: loaded ${loaded.size}, skipped ${skipped.size}" + skipped.map((n, e) => s"\n  skipped $n: $e").mkString)

  private def guardedEval(repl: Repl, state: SessionState, session: SessionPaths, operation: String, req: Obj): Obj =
    // Record the evaluation's top-level definitions before it runs, so saveHelper in the same evaluation finds them;
    // a failed evaluation puts the previous record back.
    val candidate = scala.util.Try(req("code").str).toOption.toVector.flatMap(Knowledge.definitions)
      .map((name, source) => Knowledge.Helper(name, Knowledge.signature(source), "", source))
    val merged = state.definitions.filterNot(d => candidate.exists(_.name == d.name)) ++ candidate
    if candidate.nonEmpty then scala.util.Try(Knowledge.writeHelpers(session.definitions, merged))
    scala.util.Try(runEval(repl, state, session, operation, req)) match
      case scala.util.Success(response) =>
        state.setDefinitions(merged)
        response
      case scala.util.Failure(error) =>
        if candidate.nonEmpty then scala.util.Try(Knowledge.writeHelpers(session.definitions, state.definitions))
        throw error

  private def runEval(repl: Repl, state: SessionState, session: SessionPaths, operation: String, req: Obj): Obj =
    // --generation is optional: without it the call runs against the current generation (the --require check still
    // catches lost bindings); with it, a stale token is refused.
    val generation = req.value.get("generation").collect { case Str(g) => g }.getOrElse(state.generation)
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
    val evalNumber = state.recordEval(session.evals, code)
    try
      val output = repl.evaluate(code)
      reportImports(repl, state, code)
      if published.nonEmpty then
        val probe = published.map(binding => s"val _ = () => `${binding.name}`").mkString("\n")
        repl.evaluate(probe)
        state.publish(published)
      state.response("ok" -> Bool(true), "output" -> Str(output), "eval" -> ujson.Num(evalNumber))
    catch
      case NonFatal(error) if !repl.isAlive || error.isInstanceOf[TimeoutException] =>
        state.loseBindings()
        repl.restart()
        loadHelpers(repl, state, session)
        throw new RuntimeException(
          s"${Option(error.getMessage).getOrElse(error.toString)}\nREPL was restarted; previous definitions are lost."
        )
      case NonFatal(error) if Option(error.getMessage).exists(_.startsWith("Scala REPL evaluation failed")) =>
        // A wrong member or name: append the nearest real ones (see ErrorHints). The error text itself is unchanged.
        val message = error.getMessage
        val bound = state.bindings.map(_.name) ++ ErrorHints.apiNames(repl.initText)
        val hint = ErrorHints.hint(message, bound, program => scala.util.Try(repl.evaluate(program)).toOption)
        throw new RuntimeException(hint.fold(message)(h => s"$message\n$h"), error)

  private def parseEvaluation(operation: String, args: List[String]): Obj =
    def loop(rest: List[String], generation: Option[String], required: Vector[String], publish: Vector[String]): Obj =
      rest match
        case "--generation" :: token :: tail if generation.isEmpty => loop(tail, Some(token), required, publish)
        case "--require" :: name :: tail => loop(tail, generation, required :+ name, publish)
        case "--publish" :: binding :: tail => loop(tail, generation, required, publish :+ binding)
        case "--" :: tail =>
          require(tail.size == 1, "Provide one Scala argument or a quoted heredoc after --")
          Obj("op" -> operation, "generation" -> generation.fold[Value](Null)(Str(_)),
            "required" -> Arr.from(required.map(Str(_))), "publish" -> Arr.from(publish.map(Str(_))),
            "code" -> tail.head)
        case _ => throw new IllegalArgumentException(s"$operation needs code after --: scala_repl_add $operation --require NAME -- <<'EOF' ... EOF")
    loop(args, None, Vector.empty, Vector.empty)

  private def handleRequest(repl: Repl, state: SessionState, session: SessionPaths, value: Value): (Obj, Boolean) =
    val requestObject = value match
      case obj: Obj => obj
      case _ => throw new IllegalArgumentException("Request must be a JSON object")
    requestObject.value.get("op") match
      case Some(Str("status")) =>
        state.response("ok" -> Bool(true), "pid" -> Str(ProcessHandle.current().pid().toString), "helpers" -> state.helperJson, "evals" -> ujson.Num(state.evalCount)) -> false
      case Some(Str(operation @ ("init" | "continue"))) =>
        guardedEval(repl, state, session, operation, requestObject) -> false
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
            "eval" -> result("eval"),
            "bindings" -> result("bindings")
          )))
        case "stop" =>
          if rest.nonEmpty then throw new IllegalArgumentException("stop takes no additional arguments")
          sendRequest(root, Obj("op" -> Str("stop")))
          // The server answers before it shuts down; wait until it has removed its socket, so an immediate start
          // does not connect to the closing server ("Bridge connection closed before sending a request").
          val socket = paths(root).socket
          val deadline = System.nanoTime() + 30_000_000_000L
          while Files.exists(socket) && System.nanoTime() < deadline do Thread.sleep(50)
          println(if Files.exists(socket) then "REPL stopping (socket still present after 30 s)" else "REPL stopped")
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