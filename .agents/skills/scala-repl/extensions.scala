import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.meta.internal.metap.PrinterSymtab
import scala.meta.internal.semanticdb as sdb
import scala.meta.internal.semanticdb.SymbolInformation.{Kind, Property}
import scala.meta.metap.Format
import scala.util.Try
import tastyquery.Contexts.Context
import tastyquery.Symbols.*
import tastyquery.Types.*

/** Extension methods, implicit conversions and given instances that apply to a type, one line each, in the describe format:
  * "ext (s: String) def toTitle: String  // graphx.util.Text", "given Show[Span]  // fx.Span".
  *
  * Scopes, cheapest first: Implicit (companions of the type, its parents and type arguments, and package objects), Imported
  * (what the session imported: Extensions.currentImports), Classpath (every object the TASTy classpath and the SemanticDB
  * index hold; built on first use, so describe only reports it as a footer and describeExt / describeGivens run it).
  *
  * Sources: TASTy (tasty-query) reads library and compiled project classes exactly (Extension and Given flags, Scala 2 implicit
  * classes). SemanticDB has no extension flag, so project objects without TASTy on the classpath are read from the index and
  * a Scala 3 extension is recognised by its source: the definition line, or the nearest less indented line above it, starts
  * with "extension". Precision: receivers match by class (type arguments and bounds are not checked); a bare type-variable
  * receiver counts only when the member needs a typeclass instance (using Show[A]) that exists for the type.
  */
object Extensions:
  import TypeDescription.Member
  import LibraryTypes.{Env, boundsText, isPublic, locateByName, noiseClasses, showType, sigOf, tastyClass, tastyModule, termMember, withCtx}

  enum Scope(val label: String):
    case Implicit extends Scope("implicit")
    case Imported extends Scope("imported")
    case Classpath extends Scope("classpath")

  /** text is the whole output line; key identifies it without the comment. importHint is shown for classpath-only lines. */
  final case class Line(scope: Scope, member: Member, comment: String, importHint: String):
    def key: String = member.text("")
    def text: String =
      key + (if comment.isEmpty then "" else s"  // $comment") + (if scope == Scope.Classpath && importHint.nonEmpty then s"  [$importHint]" else "")
    def isGiven: Boolean = member.word == "given"

  // ---- session state -----------------------------------------------------------------------------------------------

  /** Imports every REPL session starts with (repl-init.scala), in addition to the always-visible scala.Predef. */
  val DefaultImports: Vector[String] = Vector("scala.Predef.*", "scala.jdk.CollectionConverters.*", "io.circe.generic.auto.*")
  private val session = new AtomicReference(Vector.empty[String])
  /** The bridge reports the import lines of the evaluations that succeeded, so describe sees what the session imported. */
  def setSessionImports(lines: Seq[String]): Unit = session.set(lines.toVector.map(_.trim).filter(_.nonEmpty).distinct)
  def currentImports: Vector[String] = (DefaultImports ++ session.get).distinct
  /** Directory holding the sources the SemanticDB uris are relative to (for the extension heuristic). */
  val sourceRoot = new AtomicReference[String](".")
  private val classpathBuilt = new AtomicBoolean(false)
  /** Tests switch TASTy off to exercise the SemanticDB-only path for project objects. */
  val useTasty = new AtomicBoolean(true)
  @volatile private var lastScan = (0L, 0)
  /** Milliseconds and module count of the one classpath scan (0 until it ran). */
  def classpathScan: (Long, Int) = lastScan

  // ---- candidates --------------------------------------------------------------------------------------------------

  private final case class Recv(cls: Option[String], generic: Boolean)
  private val NoRecv = Recv(None, false)
  private final case class Cand(isGiven: Boolean, name: String, owner: String, via: String, recv: Recv, needs: Vector[String], line: Member)
  private final case class GivenC(isGiven: Boolean, name: String, owner: String, tc: String, args: Vector[Recv], argTexts: Vector[String], text: String)
  private final case class Mod(fqn: String, exts: Vector[Cand], givens: Vector[GivenC])
  private final case class TcExt(param: String, index: Int, member: Member)

  private val anyNames = Set("scala.Any", "java.lang.Object", "scala.AnyRef")
  private val ConvWords = Set("def", "val", "lazy val", "var")

  private def shortOf(fqn: String): String = fqn.split('.').lastOption.getOrElse(fqn)

  private def replaceWord(s: String, from: String, to: String): String =
    if from == to then s else ("\\b" + java.util.regex.Pattern.quote(from) + "\\b").r.replaceAllIn(s, java.util.regex.Matcher.quoteReplacement(to))

  private def substMember(m: Member, from: String, to: String): Member =
    m.copy(word = replaceWord(m.word, from, to), tail = replaceWord(m.tail, from, to), ret = replaceWord(m.ret, from, to))

  private def asConversion(word: String, m: Member): Member = Member(word, m.name, m.tail, m.ret, None)

  extension [A](xs: Vector[A]) private def ifEmpty(other: => Vector[A]): Vector[A] = if xs.isEmpty then other else xs

  // ---- TASTy -------------------------------------------------------------------------------------------------------

  private def fqnOf(c: ClassSymbol): String = c.displayFullName.stripSuffix("$")

  private def isTypeVar(t: TypeOrWildcard)(using Context): Boolean = t match
    case _: TypeParamRef => true
    case tr: TypeRef => tr.optSymbol.exists(s => s.isInstanceOf[ClassTypeParamSymbol] || s.isInstanceOf[LocalTypeParamSymbol])
    case _ => false

  private def deprecated(s: Symbol)(using Context): Boolean =
    Try(s.annotations.exists(a => a.symbol.displayFullName == "scala.deprecated")).getOrElse(false)

  private def classOf(t: Type)(using Context): Option[ClassSymbol] =
    Try(t.dealias).toOption.flatMap {
      case tr: TypeRef => tr.optSymbol.collect { case c: ClassSymbol => c }
      case a: AppliedType => classOf(a.tycon)
      case a: AnnotatedType => classOf(a.typ)
      case _ => None
    }
  /** The class a type stands for, or the opaque type itself (opaque type Millis = Long has no class). */
  private def classNameOf(t: Type)(using Context): Option[String] =
    classOf(t).map(fqnOf).orElse(Try(t.dealias).toOption.collect { case tr: TypeRef => tr.optSymbol.collect { case tm: TypeMemberSymbol => tm.displayFullName } }.flatten)

  private def boundsOf(tpe: TypeOrMethodic): Map[String, Type] = tpe match
    case p: PolyType => p.paramNames.map(_.toString).zip(p.paramTypeBounds.map(_.high)).toMap
    case _ => Map.empty

  private def recvOf(t: Type, bounds: Map[String, Type])(using Context): Recv =
    if isTypeVar(t) then
      val bound = t match
        case p: TypeParamRef => bounds.get(p.paramName.toString).flatMap(classNameOf).filterNot(anyNames)
        case _ => None
      Recv(bound, bound.isEmpty)
    else Recv(classNameOf(t), false)

  private def clausesOf(t: TypeOrMethodic): (Vector[MethodType], Type) = t match
    case p: PolyType => clausesOf(p.resultType)
    case m: MethodType =>
      val (cs, r) = clausesOf(m.resultType)
      (m +: cs, r)
    case ty: Type => (Vector.empty, ty)

  /** Typeclasses (as class names) that the contextual or implicit parameters require of a type variable: using Show[A]. */
  private def needsOf(tpe: TypeOrMethodic)(using Context): Vector[String] =
    clausesOf(tpe)._1.filter(c => c.isContextual || c.isImplicit).flatMap(_.paramTypes).collect {
      case a: AppliedType if a.args.exists(isTypeVar) => classNameOf(a.tycon)
    }.flatten.distinct

  private final case class Split(tparams: String, recvName: String, recvTpe: Type, rest: TypeOrMethodic, bounds: Map[String, Type])

  /** Leading type parameters, then the one receiver parameter of an extension, and the remaining signature. */
  private def split(tpe: TypeOrMethodic, env: Env)(using Context): Option[Split] =
    def first(m: MethodType, tps: String, bounds: Map[String, Type]): Option[Split] =
      if m.isContextual || m.isImplicit || m.paramTypes.size != 1 then None
      else Some(Split(tps, m.paramNames.head.toString, m.paramTypes.head, m.resultType, bounds))
    tpe match
      case p: PolyType =>
        val tps = p.paramNames.zip(p.paramTypeBounds).map((n, b) => n.toString + boundsText(b, env)).mkString("[", ", ", "]")
        p.resultType match
          case m: MethodType => first(m, tps, boundsOf(p))
          case _ => None
      case m: MethodType => first(m, "", Map.empty)
      case _ => None

  private val targetMembersCache = TrieMap.empty[String, Vector[(Member, Vector[String])]]

  /** Public value and method members a conversion's target class declares, with the typeclasses each one needs. */
  private def targetMembers(target: ClassSymbol)(using Context): Vector[(Member, Vector[String])] =
    targetMembersCache.getOrElseUpdate(fqnOf(target), {
      val env = Env(Map.empty)
      // declared members only: a conversion to StringOps or WrappedString would otherwise bring in all of Seq
      target.declarations.toVector.collect { case t: TermSymbol if !deprecated(t) => t }.flatMap { t =>
        Try(termMember(t, target, env, None, false)).toOption.flatten.filter(m => ConvWords(m.word)).map { m =>
          m -> Try(needsOf(t.typeAsSeenFrom(target.thisType))).getOrElse(Vector.empty)
        }
      }.distinctBy((m, _) => LibraryTypes.keyOf(m))
    })

  private def convLines(owner: String, name: String, isGiven: Boolean, recv: Recv, recvName: String, recvText: String, target: ClassSymbol, declNeeds: Vector[String])(using Context): Vector[Cand] =
    val via = s"${shortOf(fqnOf(target))} via ${shortOf(owner)}.$name"
    targetMembers(target).collect {
      case (m, needs) if !(m.word == "val" && m.name == recvName) && (!recv.generic || (declNeeds ++ needs).nonEmpty) =>
        Cand(isGiven, name, owner, via, recv, (declNeeds ++ needs).distinct, asConversion(s"ext ($recvName: $recvText) def", m))
    }

  private def instanceOf(tpe: Type, owner: String, name: String, isGiven: Boolean)(using Context): Vector[GivenC] = tpe match
    case a: AppliedType =>
      classNameOf(a.tycon).fold(Vector.empty)(tc => Vector(GivenC(isGiven, name, owner, tc,
        a.args.toVector.map { case ty: Type => recvOf(ty, Map.empty); case _ => NoRecv },
        a.args.toVector.map { case ty: Type => showType(ty, Env(Map.empty)); case _ => "?" }, showType(tpe, Env(Map.empty)))))
    case _ => Vector.empty

  private final case class Scanned(exts: Vector[Cand], givens: Vector[GivenC]):
    def ++(o: Scanned): Scanned = Scanned(exts ++ o.exts, givens ++ o.givens)
  private val NoScan = Scanned(Vector.empty, Vector.empty)

  private def extCand(t: TermSymbol, tpe: TypeOrMethodic, owner: String, isGiven: Boolean)(using Context): Option[Cand] =
    val env = Env(Map.empty)
    split(tpe, env).map { sp =>
      val (tail, ret) = sigOf(sp.rest, env)
      Cand(isGiven, t.name.toString, owner, "", recvOf(sp.recvTpe, sp.bounds), needsOf(tpe),
        Member(s"ext ${sp.tparams}(${sp.recvName}: ${showType(sp.recvTpe, env)}) def", t.name.toString, tail, ret, None))
    }

  /** An implicit def, implicit val, given or given conversion: either a conversion (one explicit parameter) or an instance. */
  private def instanceOrConv(t: TermSymbol, tpe: TypeOrMethodic, owner: String)(using Context): Scanned =
    val (clauses, result) = clausesOf(tpe)
    val explicit = clauses.filterNot(c => c.isContextual || c.isImplicit)
    val needs = needsOf(tpe)
    val name = t.name.toString
    val isGiven = t.isGivenOrUsing
    val env = Env(Map.empty)
    def conv(from: Type, fromName: String, to: Type): Scanned =
      classOf(to).filterNot(deprecated).fold(NoScan)(c => Scanned(convLines(owner, name, isGiven, recvOf(from, boundsOf(tpe)), fromName, showType(from, env), c, needs), Vector.empty))
    if explicit.size == 1 && explicit.head.paramTypes.size == 1 then conv(explicit.head.paramTypes.head, explicit.head.paramNames.head.toString, result)
    else if explicit.isEmpty then result match
      case a: AppliedType if classNameOf(a.tycon).contains("scala.Conversion") && a.args.size == 2 =>
        (a.args(0), a.args(1)) match
          case (from: Type, to: Type) => conv(from, "x", to) ++ Scanned(Vector.empty, instanceOf(a, owner, name, isGiven))
          case _ => NoScan
      case other => Scanned(Vector.empty, instanceOf(other, owner, name, isGiven))
    else NoScan

  private def scanDecl(d: TermOrTypeSymbol, seenFrom: ClassSymbol, owner: String, inGiven: Boolean, depth: Int)(using Context): Scanned = d match
    case t: TermSymbol if isPublic(t) && t.isModuleVal && depth == 0 && (t.isGivenOrUsing || t.isImplicit) =>
      // given Show[Span] with { ... } and implicit object: the module class holds the instance and its extension methods
      t.moduleClass.fold(NoScan) { c =>
        val nestedOwner = owner + "." + t.name.toString
        val inner = c.declarations.foldLeft(NoScan)((acc, x) => acc ++ Try(scanDecl(x, c, nestedOwner, true, 1)).getOrElse(NoScan))
        val instance = c.parents.collectFirst { case a: AppliedType => a }.toVector.flatMap(a => instanceOf(a, owner, t.name.toString, t.isGivenOrUsing))
        inner ++ Scanned(Vector.empty, instance)
      }
    case t: TermSymbol if isPublic(t) && !t.isParamAccessor && !t.isModuleVal && !deprecated(t) =>
      val tpe = Try(t.typeAsSeenFrom(seenFrom.thisType)).getOrElse(t.declaredType)
      if t.isExtensionMethod then Scanned(extCand(t, tpe, owner, inGiven).toVector, Vector.empty)
      else if t.isGivenOrUsing || t.isImplicit then instanceOrConv(t, tpe, owner)
      else NoScan
    case _ => NoScan

  private def scanModule(m: ClassSymbol)(using Context): Mod =
    val owner = fqnOf(m)
    val all = m.linearization.filterNot(c => noiseClasses(c.displayFullName)).foldLeft(NoScan) { (acc, c) =>
      c.declarations.foldLeft(acc)((a, d) => a ++ Try(scanDecl(d, m, owner, false, 0)).getOrElse(NoScan))
    }
    // a bare type-variable receiver with no typeclass need would apply to every type: skip those
    Mod(owner, all.exts.filter(c => !c.recv.generic || c.needs.nonEmpty), all.givens)

  private val tastyMods = TrieMap.empty[String, Option[Mod]]
  private def tastyMod(fqn: String): Option[Mod] =
    if !useTasty.get then None else tastyMods.getOrElseUpdate(fqn, withCtx(tastyModule(fqn).map(scanModule)).flatten)

  private val tcCache = TrieMap.empty[String, Vector[TcExt]]
  /** Extension methods a typeclass declares on its own type parameter: trait Show[A]: extension (a: A) def show. */
  private def tastyTcSyntax(tc: String): Vector[TcExt] =
    tcCache.getOrElseUpdate(tc, withCtx {
      tastyClass(tc).toVector.flatMap { cls =>
        val names = cls.typeParams.map(_.name.toString)
        val env = Env(Map.empty)
        cls.declarations.collect { case t: TermSymbol if t.isExtensionMethod && isPublic(t) => t }.flatMap { t =>
          Try(t.typeAsSeenFrom(cls.thisType)).toOption.flatMap(tpe => split(tpe, env)).flatMap { sp =>
            val param = showType(sp.recvTpe, env)
            val (tail, ret) = sigOf(sp.rest, env)
            Some(names.indexOf(param)).filter(_ >= 0).map(i => TcExt(param, i, Member(s"ext ${sp.tparams}(${sp.recvName}: $param) def", t.name.toString, tail, ret, None)))
          }
        }
      }
    }.getOrElse(Vector.empty))

  // ---- SemanticDB (project objects without TASTy) -------------------------------------------------------------------

  private final case class ByName(ix: SemanticIndex, byFqn: Map[String, Vector[String]], packageObjects: Map[String, Vector[String]])
  private val byNameCache = new AtomicReference[Option[ByName]](None)

  /** class-like symbols by qualified name, and the package objects of each package; built once per index. */
  private def names(ix: SemanticIndex): ByName =
    byNameCache.get.filter(_.ix eq ix).getOrElse {
      val kinds: Set[Kind] = Set(Kind.CLASS, Kind.TRAIT, Kind.INTERFACE, Kind.OBJECT, Kind.PACKAGE_OBJECT)
      val all = ix.symbols.valuesIterator.filter(i => ix.isGlobal(i.symbol) && kinds(i.kind))
        .map(i => TypeDescription.qualifiedName(ix, i.symbol) -> i.symbol).toVector
      val byFqn = all.groupMap(_._1)(_._2)
      val pkgs = all.collect { case (q, s) if s.endsWith(".") && (shortOf(q) == "package" || shortOf(q).endsWith("$package")) => q.dropRight(shortOf(q).length + 1) -> q }.groupMap(_._1)(_._2)
      val built = ByName(ix, byFqn, pkgs)
      byNameCache.set(Some(built))
      built
    }

  private val sourceCache = TrieMap.empty[String, Option[Vector[String]]]
  private def sourceLines(uri: String): Option[Vector[String]] =
    val root = java.nio.file.Paths.get(sourceRoot.get).toAbsolutePath.normalize
    sourceCache.getOrElseUpdate(root.toString + "|" + uri, {
      val direct = root.resolve(uri)
      val candidates = direct +: Try(java.nio.file.Files.list(root).iterator.asScala.map(_.resolve(uri)).toVector).getOrElse(Vector.empty)
      candidates.find(p => java.nio.file.Files.isRegularFile(p)).flatMap(p => Try(java.nio.file.Files.readAllLines(p).asScala.toVector).toOption)
    })

  /** Scala 3 extension by source: "extension (...) def f" on the line, or the nearest less indented line above starts with extension. */
  def isExtensionSource(lines: Vector[String], defLine: Int): Boolean =
    lines.lift(defLine).exists { line =>
      val defAt = line.indexOf("def ")
      val before = if defAt >= 0 then line.take(defAt) else line
      if """(^|\s)extension\s*[\[(]""".r.findFirstIn(before).isDefined then true
      else
        val indent = line.takeWhile(_ == ' ').length
        Iterator.range(defLine - 1, -1, -1).map(lines).filter(l => l.trim.nonEmpty && !l.trim.startsWith("//") && !l.trim.startsWith("*"))
          .find(_.takeWhile(_ == ' ').length < indent).exists(_.trim.startsWith("extension"))
    }

  private def isExtensionSymbol(ix: SemanticIndex, symbol: String): Boolean =
    ix.occurrencesOf(symbol).collectFirst { case (uri, o) if o.role.toString == "DEFINITION" && o.range.isDefined => (uri, o.range.get.startLine) }
      .exists((uri, line) => sourceLines(uri).exists(isExtensionSource(_, line)))

  private def balanced(s: String, open: Char, close: Char): String =
    val depths = s.scanLeft(0)((d, c) => if c == open then d + 1 else if c == close then d - 1 else d)
    val end = depths.indexWhere(_ == 0, 1)
    if s.startsWith(open.toString) && end > 0 then s.take(end) else ""

  /** (type parameters, receiver clause, rest) of a printed signature tail such as "[A](xs: List[A])(k: Int): Int". */
  def splitTail(tail: String): Option[(String, String, String)] =
    val tps = if tail.startsWith("[") then balanced(tail, '[', ']') else ""
    val after = tail.drop(tps.length)
    Some(balanced(after, '(', ')')).filter(_.nonEmpty).map(recv => (tps, recv, after.drop(recv.length)))

  private def tref(t: sdb.Type): Option[sdb.TypeRef] = t match
    case r: sdb.TypeRef => Some(r)
    case a: sdb.AnnotatedType => tref(a.tpe)
    case _ => None

  private def printed(symtab: PrinterSymtab, t: sdb.Type): String = Try(sdb.Print.tpe(Format.Compact, t, symtab)).getOrElse("")

  private def symbolFqn(ix: SemanticIndex, symbol: String): String =
    val project = names(ix).byFqn.collectFirst { case (q, syms) if syms.contains(symbol) => q }
    project.getOrElse {
      val plain = symbol.stripSuffix("#").stripSuffix(".").replace('/', '.')
      withCtx(tastyClass(plain).map(fqnOf)).flatten.getOrElse(plain)
    }

  private def indexRecv(ix: SemanticIndex, t: sdb.Type): Recv =
    tref(t).fold(NoRecv) { r =>
      if ix.info(r.symbol).exists(_.kind == Kind.TYPE_PARAMETER) then Recv(None, true) else Recv(Some(symbolFqn(ix, r.symbol)), false)
    }

  private def paramInfos(ix: SemanticIndex, ms: sdb.MethodSignature): Vector[Vector[sdb.SymbolInformation]] =
    ms.parameterLists.toVector.map(_.symlinks.toVector.flatMap(ix.info))

  private def valueType(i: sdb.SymbolInformation): Option[sdb.Type] = i.signature match
    case v: sdb.ValueSignature => Some(v.tpe)
    case _ => None

  private def classDecls(ix: SemanticIndex, symbol: String): Vector[sdb.SymbolInformation] =
    ix.info(symbol).toVector.flatMap(_.signature match
      case cs: sdb.ClassSignature => cs.declarations.toVector.flatMap(_.symlinks).flatMap(ix.info)
      case _ => Vector.empty)

  private def indexDecls(ix: SemanticIndex, objSymbol: String): Vector[sdb.SymbolInformation] =
    classDecls(ix, objSymbol) ++ ix.info(objSymbol).toVector.flatMap(_.signature match
      case cs: sdb.ClassSignature => TypeDescription.parentWalk(ix, cs)._1.flatMap(p => classDecls(ix, p.symbol))
      case _ => Vector.empty)

  private def hasProp(i: sdb.SymbolInformation, p: Property): Boolean = (i.properties & p.value) != 0
  private def isPrivate(i: sdb.SymbolInformation): Boolean = i.access match
    case _: sdb.PrivateAccess | _: sdb.PrivateThisAccess => true
    case _ => false

  private def indexInstance(ix: SemanticIndex, symtab: PrinterSymtab, t: sdb.Type, owner: String, name: String, isGiven: Boolean): Vector[GivenC] =
    tref(t).filter(_.typeArguments.nonEmpty).toVector.map { r =>
      GivenC(isGiven, name, owner, symbolFqn(ix, r.symbol), r.typeArguments.toVector.map(indexRecv(ix, _)), r.typeArguments.toVector.map(printed(symtab, _)), printed(symtab, r))
    }

  private def indexConvMembers(ix: SemanticIndex, target: String, owner: String, name: String, isGiven: Boolean, recv: Recv, recvName: String, recvText: String): Vector[Cand] =
    val via = s"${shortOf(symbolFqn(ix, target))} via ${shortOf(owner)}.$name"
    TypeDescription.describeSymbol(ix, target).toVector.flatMap(d => d.declared).filter(m => ConvWords(m.word) && !(m.word == "val" && m.name == recvName))
      .map(m => Cand(isGiven, name, owner, via, recv, Vector.empty, asConversion(s"ext ($recvName: $recvText) def", m)))

  /** given Conversion[A, B]: the members of B apply to A. */
  private def indexGivenConv(ix: SemanticIndex, symtab: PrinterSymtab, ret: sdb.Type, owner: String, name: String, isGiven: Boolean): Vector[Cand] =
    tref(ret).filter(r => r.symbol == "scala/Conversion#" && r.typeArguments.size == 2).toVector.flatMap { r =>
      val (from, to) = (r.typeArguments(0), r.typeArguments(1))
      tref(to).map(_.symbol).filter(s => ix.info(s).exists(_.signature.isInstanceOf[sdb.ClassSignature])).toVector
        .flatMap(tgt => indexConvMembers(ix, tgt, owner, name, isGiven, indexRecv(ix, from), "x", printed(symtab, from)))
    }

  private def scanIndexDecl(ix: SemanticIndex, symtab: PrinterSymtab, i: sdb.SymbolInformation, owner: String, inGiven: Boolean, depth: Int): Scanned =
    if isPrivate(i) || i.displayName.contains('$') then NoScan
    else
      val name = i.displayName
      val isGiven = hasProp(i, Property.GIVEN)
      val isImplicit = hasProp(i, Property.IMPLICIT)
      i.kind match
        case Kind.METHOD | Kind.FIELD | Kind.MACRO =>
          i.signature match
            case ms: sdb.MethodSignature =>
              val params = paramInfos(ix, ms)
              val explicit = params.map(_.filterNot(p => hasProp(p, Property.IMPLICIT) || hasProp(p, Property.GIVEN)))
              if params.nonEmpty && params.head.nonEmpty && !isImplicit && !isGiven && isExtensionSymbol(ix, i.symbol) then
                // an extension: the first parameter list is the receiver; later using clauses name the typeclasses it needs
                val needs = params.tail.flatMap(_.filter(p => hasProp(p, Property.IMPLICIT) || hasProp(p, Property.GIVEN)).flatMap(valueType).flatMap(tref)
                  .filter(_.typeArguments.nonEmpty).map(r => symbolFqn(ix, r.symbol))).distinct
                (for
                  member <- TypeDescription.memberOf(ix, symtab, i, None)
                  parts <- splitTail(member.tail)
                  recvType <- params.head.headOption.flatMap(valueType)
                yield Cand(inGiven, name, owner, "", indexRecv(ix, recvType), needs, Member(s"ext ${parts._1}${parts._2} def", name, parts._3, member.ret, None)))
                  .fold(NoScan)(c => Scanned(Vector(c), Vector.empty))
              else if (isGiven || isImplicit) && explicit.count(_.nonEmpty) == 1 && explicit.head.size == 1 then
                val p = explicit.head.head
                val target = tref(ms.returnType).map(_.symbol).filter(s => ix.info(s).exists(_.signature.isInstanceOf[sdb.ClassSignature]))
                (valueType(p), target) match
                  case (Some(from), Some(tgt)) =>
                    Scanned(indexConvMembers(ix, tgt, owner, name, isGiven, indexRecv(ix, from), p.displayName, printed(symtab, from)), Vector.empty)
                  case _ => NoScan
              else if (isGiven || isImplicit) && explicit.forall(_.isEmpty) then
                Scanned(indexGivenConv(ix, symtab, ms.returnType, owner, name, isGiven), indexInstance(ix, symtab, ms.returnType, owner, name, isGiven))
              else NoScan
            case v: sdb.ValueSignature if isGiven || isImplicit =>
              Scanned(indexGivenConv(ix, symtab, v.tpe, owner, name, isGiven), indexInstance(ix, symtab, v.tpe, owner, name, isGiven))
            case _ => NoScan
        case Kind.CLASS if isImplicit && !isGiven =>
          val ctor = classDecls(ix, i.symbol).find(_.kind == Kind.CONSTRUCTOR)
          ctor.flatMap(_.signature match
            case ms: sdb.MethodSignature => paramInfos(ix, ms).headOption.flatMap(_.headOption)
            case _ => None).flatMap(p => valueType(p).map(p -> _)).fold(NoScan) { (p, from) =>
            Scanned(indexConvMembers(ix, i.symbol, owner, name, false, indexRecv(ix, from), p.displayName, printed(symtab, from)), Vector.empty)
          }
        case Kind.OBJECT | Kind.CLASS if isGiven && depth == 0 =>
          i.signature match
            case cs: sdb.ClassSignature =>
              val nestedOwner = owner + "." + name
              val inner = classDecls(ix, i.symbol).foldLeft(NoScan)((acc, x) => acc ++ scanIndexDecl(ix, symtab, x, nestedOwner, true, 1))
              val instances = cs.parents.toVector.flatMap(p => indexInstance(ix, symtab, p, owner, name, true))
              inner ++ Scanned(Vector.empty, instances.take(1))
            case _ => NoScan
        case _ => NoScan

  private def symtabOf(ix: SemanticIndex): PrinterSymtab = new PrinterSymtab:
    def info(symbol: String): Option[sdb.SymbolInformation] = ix.info(symbol)

  private def indexMod(ix: SemanticIndex, fqn: String): Option[Mod] =
    val objects = names(ix).byFqn.getOrElse(fqn, Vector.empty).filter(_.endsWith("."))
    if objects.isEmpty then None
    else
      val symtab = symtabOf(ix)
      val all = objects.flatMap(indexDecls(ix, _)).foldLeft(NoScan)((acc, i) => acc ++ Try(scanIndexDecl(ix, symtab, i, fqn, false, 0)).getOrElse(NoScan))
      Some(Mod(fqn, all.exts, all.givens))

  private def indexTcSyntax(ix: SemanticIndex, tc: String): Vector[TcExt] =
    val symtab = symtabOf(ix)
    names(ix).byFqn.getOrElse(tc, Vector.empty).filter(_.endsWith("#")).flatMap { sym =>
      val tparams = ix.info(sym).toVector.flatMap(_.signature match
        case cs: sdb.ClassSignature => cs.typeParameters.toVector.flatMap(_.symlinks).flatMap(ix.info).map(_.displayName)
        case _ => Vector.empty)
      classDecls(ix, sym).filter(i => i.kind == Kind.METHOD && !isPrivate(i) && isExtensionSymbol(ix, i.symbol)).flatMap { i =>
        for
          ms <- Some(i.signature).collect { case m: sdb.MethodSignature => m }
          member <- TypeDescription.memberOf(ix, symtab, i, None)
          parts <- splitTail(member.tail)
          recvType <- paramInfos(ix, ms).headOption.flatMap(_.headOption).flatMap(valueType)
          param = printed(symtab, recvType)
          idx = tparams.indexOf(param)
          if idx >= 0
        yield TcExt(param, idx, Member(s"ext ${parts._1}${parts._2} def", i.displayName, parts._3, member.ret, None))
      }
    }

  // ---- modules: TASTy first, the index for project objects the classpath lacks --------------------------------------

  private def mod(ix: SemanticIndex, fqn: String): Option[Mod] = tastyMod(fqn).orElse(Try(indexMod(ix, fqn)).toOption.flatten)

  private def tcSyntax(ix: SemanticIndex, tc: String): Vector[TcExt] =
    (if useTasty.get then tastyTcSyntax(tc) else Vector.empty).ifEmpty(Try(indexTcSyntax(ix, tc)).getOrElse(Vector.empty))

  private lazy val classpathTasty: Vector[Mod] =
    val t0 = System.nanoTime
    val mods = withCtx {
      val ctx = summon[Context]
      LibraryTypes.tastyEntries.toOption.toList.flatMap(es => es.dropRight(LibraryTypes.jdkEntryCount)).flatMap(e => Try(ctx.findSymbolsByClasspathEntry(e).toList).getOrElse(Nil)).collect {
        case c: ClassSymbol if c.isModuleClass && isPublic(c) => c
      }.distinctBy(fqnOf).flatMap(c => Try(tastyMods.getOrElseUpdate(fqnOf(c), Some(scanModule(c)))).toOption.flatten).filter(m => m.exts.nonEmpty || m.givens.nonEmpty).toVector
    }.getOrElse(Vector.empty)
    lastScan = ((System.nanoTime - t0) / 1000000, mods.size)
    classpathBuilt.set(true)
    mods

  /** Every object with extensions or givens: the TASTy classpath (scanned once) and the index; cheap = index only. */
  private val indexedCache = new AtomicReference[Option[(SemanticIndex, String, Vector[Mod])]](None)

  /** Index objects with extensions or givens; cached per index and source root (the extension heuristic reads sources). */
  private def indexedMods(ix: SemanticIndex): Vector[Mod] =
    indexedCache.get.filter(c => (c._1 eq ix) && c._2 == sourceRoot.get).map(_._3).getOrElse {
      val built = names(ix).byFqn.collect { case (q, syms) if syms.exists(_.endsWith(".")) => q }.toVector.flatMap(q => Try(indexMod(ix, q)).toOption.flatten)
        .filter(m => m.exts.nonEmpty || m.givens.nonEmpty)
      indexedCache.set(Some((ix, sourceRoot.get, built)))
      built
    }

  private def classpathMods(ix: SemanticIndex, cheap: Boolean): Vector[Mod] =
    val indexed = indexedMods(ix)
    val tasty = if cheap || !useTasty.get then Vector.empty else classpathTasty
    val seen = tasty.map(_.fqn).toSet
    tasty ++ indexed.filterNot(m => seen(m.fqn)).filter(m => m.exts.nonEmpty || m.givens.nonEmpty)

  // ---- the target type ---------------------------------------------------------------------------------------------

  private final case class Target(label: String, supers: Set[String], parts: Vector[String])

  private def pkgOf(fqn: String): String = if fqn.contains('.') then fqn.take(fqn.lastIndexOf('.')) else ""

  private def libraryChain(head: String): Option[(String, Vector[String])] =
    locateByName(head).flatMap { l =>
      val viaTasty = withCtx {
        l.instance.orElse(l.module).map(c => (fqnOf(c), c.linearization.map(fqnOf).toVector))
      }.flatten
      viaTasty.orElse(l.java.map { c =>
        def chain(k: Class[?]): Vector[String] = Option(k).toVector.flatMap(x => x.getName +: (chain(x.getSuperclass) ++ x.getInterfaces.toVector.flatMap(i => chain(i))))
        (c.getName, chain(c).distinct)
      })
    }

  /** Top-level definitions of Scala 3 files live in objects named File$package inside their package. */
  private def tastyPackageObjects(pkg: String)(using Context): Vector[String] =
    Try(summon[Context].findPackage(pkg).declarations.collect { case c: ClassSymbol if c.isModuleClass && c.name.toString.stripSuffix("$").endsWith("$package") => fqnOf(c) }.toVector).getOrElse(Vector.empty)

  private def target(ix: SemanticIndex, typeName: String): Option[Target] =
    LibraryTypes.parseType(typeName).flatMap { ty =>
      val argChains = ty.args.flatMap(a => LibraryTypes.parseType(a).flatMap(t => libraryChain(t.head)).map(_._2))
      def build(label: String, chain: Vector[String]): Target =
        val fqns = chain.filterNot(c => noiseClasses(c) || anyNames(c))
        val pkgs = fqns.map(pkgOf).distinct.filter(_.nonEmpty)
        val pkgParts = pkgs.flatMap(p => Vector(p + ".package") ++ withCtx(tastyPackageObjects(p)).getOrElse(Vector.empty) ++ names(ix).packageObjects.getOrElse(p, Vector.empty))
        Target(label, chain.toSet ++ anyNames, (fqns ++ argChains.flatten.filterNot(c => noiseClasses(c) || anyNames(c)) ++ pkgParts).distinct)
      TypeDescription.resolve(ix, ty.head) match
        case TypeDescription.Resolution.Found(syms) =>
          val classes = syms.filter(_.endsWith("#")).ifEmpty(syms)
          val chains = classes.flatMap { s =>
            // opaque types and aliases are not classes: the receiver names them by their plain symbol name
            val plain = s.stripSuffix("#").stripSuffix(".").replace('/', '.')
            plain +: ix.info(s).toVector.flatMap(_.signature match
              case cs: sdb.ClassSignature =>
                val (parents, library) = TypeDescription.parentWalk(ix, cs)
                TypeDescription.qualifiedName(ix, s) +: (parents.map(p => TypeDescription.qualifiedName(ix, p.symbol)) ++ library.flatMap(l => libraryChain(l).map(_._2).getOrElse(Vector(l))))
              case _ => Vector(TypeDescription.qualifiedName(ix, s)))
          }
          Some(build(ty.head, chains.distinct))
        case TypeDescription.Resolution.Missing => libraryChain(ty.head).map((fqn, chain) => build(fqn, chain))
        case _ => None
    }

  // ---- imports -----------------------------------------------------------------------------------------------------

  private final case class Imp(path: String, onlyGivens: Boolean, wildcard: Boolean, name: String)

  private def parseImport(raw: String): Vector[Imp] =
    val text = raw.trim.stripPrefix("import").trim
    def one(s: String): Option[Imp] =
      val t = s.trim.replace(" as ", "=>").takeWhile(_ != '=')
      if !t.contains('.') then None
      else
        val path = t.take(t.lastIndexOf('.'))
        t.drop(t.lastIndexOf('.') + 1).trim match
          case "*" | "_" => Some(Imp(path, false, true, ""))
          case "given" => Some(Imp(path, true, true, ""))
          case n if n.nonEmpty => Some(Imp(path, false, false, n))
          case _ => None
    if text.contains('{') then
      val open = text.indexOf('{')
      val prefix = text.take(open).stripSuffix(".")
      text.substring(open + 1, text.lastIndexOf('}')).split(',').toVector.flatMap(sel => one(s"$prefix.${sel.trim}"))
    else text.split(',').toVector.flatMap(one)

  private final case class Sel(mod: Mod, allow: (Boolean, String) => Boolean)

  private def importedSels(ix: SemanticIndex, imports: Seq[String]): Vector[Sel] =
    imports.toVector.flatMap(parseImport).flatMap { imp =>
      mod(ix, imp.path).map(m => Sel(m, (isGiven, name) => if imp.wildcard then isGiven == imp.onlyGivens else name == imp.name))
    }

  // ---- evaluation --------------------------------------------------------------------------------------------------

  private def conforms(r: Recv, t: Target): Boolean = r.cls.exists(t.supers)

  private def importFor(owner: String, isGiven: Boolean): String = s"import $owner.${if isGiven then "given" else "*"}"

  private def ownNames(ix: SemanticIndex, typeName: String): Set[String] =
    TypeDescription.membersByText(ix, typeName).fold(Set.empty[String])(_.map(_.name).toSet)

  private def lines(ix: SemanticIndex, typeName: String, t: Target, scopes: Vector[Scope], imports: Seq[String], wantExt: Boolean, wantGivens: Boolean, cheapClasspath: Boolean = false): Vector[Line] =
    // a member the type has itself wins over one a conversion would add
    val own = if wantExt then ownNames(ix, typeName) else Set.empty[String]
    val groups: Vector[(Scope, Vector[Sel])] = scopes.map {
      case Scope.Implicit => Scope.Implicit -> t.parts.flatMap(p => mod(ix, p)).map(Sel(_, (_, _) => true))
      case Scope.Imported => Scope.Imported -> importedSels(ix, imports)
      case Scope.Classpath => Scope.Classpath -> classpathMods(ix, cheapClasspath && !classpathBuilt.get).map(Sel(_, (_, _) => true))
    }
    val instances = groups.flatMap(_._2).flatMap(s => s.mod.givens.filter(g => s.allow(g.isGiven, g.name)))
    val instanceCache = TrieMap.empty[String, Boolean]
    def hasInstance(tc: String): Boolean =
      instanceCache.getOrElseUpdate(tc, (instances ++ mod(ix, tc).toVector.flatMap(_.givens)).exists(g => g.tc == tc && g.args.exists(conforms(_, t))))
    val found = groups.flatMap { (scope, sels) =>
      sels.flatMap { s =>
        val exts = if !wantExt then Vector.empty else s.mod.exts.filter(c => !(c.via.nonEmpty && (own(c.line.name) || c.recv.cls.exists(anyNames))) && s.allow(c.isGiven, c.name) && (conforms(c.recv, t) || (c.recv.generic && c.needs.exists(hasInstance))))
          .map(c => Line(scope, c.line, if c.via.nonEmpty then c.via else c.owner, importFor(c.owner, c.isGiven)))
        val applicable = s.mod.givens.filter(g => s.allow(g.isGiven, g.name) && g.args.exists(conforms(_, t)))
        val givens = if !wantGivens then Vector.empty else applicable.map(g => Line(scope, Member("given", g.text, "", g.text, None), g.owner, if g.owner == g.tc then "" else importFor(g.owner, g.isGiven)))
        val syntax = if !wantExt then Vector.empty else applicable.flatMap { g =>
          tcSyntax(ix, g.tc).flatMap(x => g.argTexts.lift(x.index).map { arg =>
            Line(scope, substMember(x.member, x.param, arg), s"${shortOf(g.tc)} via given ${g.text}", importFor(g.owner, true))
          })
        }
        exts ++ syntax ++ givens
      }
    }
    found.distinctBy(l => (l.member.name + l.member.tail, l.isGiven)).sortBy(l => (l.scope.ordinal, if l.isGiven then 1 else 0, l.member.name, l.member.tail))

  // ---- entry points ------------------------------------------------------------------------------------------------

  /** Extension methods and givens in the implicit and imported scopes: the section describe appends. Never throws. */
  def section(ix: SemanticIndex, typeName: String, imports: Seq[String] = currentImports): Vector[Line] =
    Try(target(ix, typeName).fold(Vector.empty[Line])(t => lines(ix, typeName, t, Vector(Scope.Implicit, Scope.Imported), imports, true, true))).getOrElse(Vector.empty)

  /** Extension methods in every scope (the classpath scan runs on first use). */
  def all(ix: SemanticIndex, typeName: String, imports: Seq[String] = currentImports): Vector[Line] =
    target(ix, typeName).fold(Vector.empty[Line])(t => lines(ix, typeName, t, Vector(Scope.Implicit, Scope.Imported, Scope.Classpath), imports, true, false))

  def allGivens(ix: SemanticIndex, typeName: String, imports: Seq[String] = currentImports): Vector[Line] =
    target(ix, typeName).fold(Vector.empty[Line])(t => lines(ix, typeName, t, Vector(Scope.Implicit, Scope.Imported, Scope.Classpath), imports, false, true))

  private def lit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  /** The one footer line of describe: the classpath-wide scan is a separate call. */
  def footer(typeName: String): String = s"… ext: describeExt(${lit(typeName)})"

  private def listing(fn: String, noun: String, typeName: String, filter: String, page: Int, found: Vector[Line]): String =
    val keep = TypeDescription.matcher(filter)
    val shown = found.filter(l => keep(l.member))
    val counts = Scope.values.toVector.map(s => s"${shown.count(_.scope == s)} ${s.label}").mkString(", ")
    val filterNote = if filter.isEmpty then "" else s" filter=$filter"
    val header = s"$noun of ${LibraryTypes.shorten(typeName.trim)}  ($counts)$filterNote"
    TypeDescription.paginate(header, shown.map(_.text), page, p => s"$fn(${lit(typeName)}${if filter.isEmpty then "" else s", filter = ${lit(filter)}"}, page = $p)")

  private def missing(typeName: String): String = s"no class, trait or object matching ${lit(typeName)} in the SemanticDB index or on the REPL classpath"

  def describeExt(ix: SemanticIndex, typeName: String, filter: String = "", page: Int = 1, imports: Seq[String] = currentImports): String =
    if target(ix, typeName).isEmpty then missing(typeName) else listing("describeExt", "ext", typeName, filter, page, all(ix, typeName, imports))

  def describeGivens(ix: SemanticIndex, typeName: String, filter: String = "", page: Int = 1, imports: Seq[String] = currentImports): String =
    if target(ix, typeName).isEmpty then missing(typeName) else listing("describeGivens", "given", typeName, filter, page, allGivens(ix, typeName, imports))

  /** Extension methods near a wrong member name, for the compile-error hint: implicit and imported scope, plus the classpath
    * only when the classpath scan already ran, and the SemanticDB index always (so a hint never pays the scan). A classpath line says which import fixes it. */
  def nearLines(ix: SemanticIndex, typeName: String, wrong: String, n: Int = 3, imports: Seq[String] = currentImports): Vector[String] =
    Try {
      target(ix, typeName).toVector.flatMap { t =>
        val found = lines(ix, typeName, t, Vector(Scope.Implicit, Scope.Imported, Scope.Classpath), imports, true, false, cheapClasspath = true)
        val close = TypeDescription.nearest(wrong, found.map(_.member.name).distinct, n, math.max(2, wrong.length / 3))
        found.filter(l => close.contains(l.member.name)).sortBy(l => (close.indexOf(l.member.name), l.scope.ordinal)).take(n).map(_.text)
      }
    }.getOrElse(Vector.empty)
