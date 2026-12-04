import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import scala.meta.internal.metap.PrinterSymtab
import scala.meta.internal.semanticdb as sdb
import scala.meta.internal.semanticdb.SymbolInformation.{Kind, Property}
import scala.meta.metap.Format
import scala.util.Try

/** Compact, paginated descriptions of project types from the SemanticDB index: one member per line, signature only.
  * Pure over a SemanticIndex, so it is tested against a compiled fixture (tests/DescribeTests.scala) without a REPL.
  * Library types are not in the index: parents are named in the header (+lib), and a name or value that the index does
  * not know is described by LibraryTypes (TASTy or reflection from the REPL classpath).
  */
object TypeDescription:
  val PageSize = 20

  /** word is def/val/var/lazy val/given/type/class/trait/object/new; tail is the printed signature after the name. */
  final case class Member(word: String, name: String, tail: String, ret: String, origin: Option[String]):
    def text(prefix: String): String =
      if word == "new" then s"new$tail" else s"$word $prefix$name$tail"
    def key: String = s"$word $name${tail.stripSuffix(ret)}"

  final case class Described(title: String, declared: Vector[Member], inherited: Vector[Member], library: Vector[String])

  enum Resolution:
    case Found(symbols: Vector[String])
    case Ambiguous(symbols: Vector[String])
    case Missing

  private val classKinds: Set[Kind] = Set(Kind.CLASS, Kind.TRAIT, Kind.INTERFACE, Kind.OBJECT, Kind.PACKAGE_OBJECT)
  private val noiseParents: Set[String] = Set(
    "java/lang/Object#", "scala/Any#", "scala/AnyRef#", "scala/AnyVal#", "scala/Matchable#", "scala/Product#",
    "scala/Serializable#", "java/io/Serializable#", "scala/Equals#")
  private val boilerplate: Set[String] = Set(
    "toString", "hashCode", "equals", "canEqual", "productArity", "productElement", "productElementName",
    "productElementNames", "productIterator", "productPrefix", "writeReplace", "clone", "finalize")

  private def has(i: sdb.SymbolInformation, p: Property): Boolean = (i.properties & p.value) != 0

  private def isPrivate(i: sdb.SymbolInformation): Boolean = i.access match
    case _: sdb.PrivateAccess | _: sdb.PrivateThisAccess => true
    case _ => false

  private def symtabOf(ix: SemanticIndex): PrinterSymtab = new PrinterSymtab:
    def info(symbol: String): Option[sdb.SymbolInformation] = ix.info(symbol)

  private def qualified(ix: SemanticIndex, symbol: String): String =
    ix.ownerChain(symbol).map(ix.displayName).filter(_.nonEmpty).mkString(".")

  /** Dotted owner path without the synthetic package objects Scala 3 puts top-level definitions in (fx.Meters, not fx.fx.Meters). */
  def qualifiedName(ix: SemanticIndex, symbol: String): String =
    ix.ownerChain(symbol).filterNot(s => s.endsWith("$package.") || s.endsWith("/package.")).map(ix.displayName).filter(_.nonEmpty).mkString(".")

  /** The compact member line of a symbol, as describe prints it (None for hidden or synthetic ones). */
  def memberOf(ix: SemanticIndex, symtab: PrinterSymtab, i: sdb.SymbolInformation, origin: Option[String]): Option[Member] = toMember(ix, symtab, i, origin)

  private def lit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  // ---- resolving a name or an erased runtime class to indexed symbols -------------------------------------------

  private val classIndexCache = new java.util.concurrent.atomic.AtomicReference[Option[(SemanticIndex, Vector[(sdb.SymbolInformation, String)])]](None)

  /** Every global class-like symbol with its qualified name; built once per index (resolve runs several times per describe). */
  private def classIndex(ix: SemanticIndex): Vector[(sdb.SymbolInformation, String)] =
    classIndexCache.get.filter(_._1 eq ix).map(_._2).getOrElse {
      val built = ix.symbols.valuesIterator.filter(i => ix.isGlobal(i.symbol) && classKinds(i.kind)).map(i => i -> qualifiedName(ix, i.symbol)).toVector
      classIndexCache.set(Some((ix, built)))
      built
    }

  def resolve(ix: SemanticIndex, name: String): Resolution =
    val wanted = name.trim.replace('/', '.').stripSuffix("#").stripSuffix(".")
    val all = classIndex(ix)
    val exact = all.filter(_._2 == wanted)
    val hits = if exact.nonEmpty then exact else all.filter((i, q) => i.displayName == wanted || q.endsWith("." + wanted))
    val groups = hits.groupBy((i, _) => (ix.owner(i.symbol), i.displayName))
    val ordered = hits.map(_._1.symbol).sortBy(s => (qualified(ix, s), if s.endsWith("#") then 0 else 1))
    if hits.isEmpty then Resolution.Missing
    else if groups.size == 1 then Resolution.Found(ordered)
    else Resolution.Ambiguous(ordered)

  /** Candidate symbols for a JVM class name such as fx.Circle, fx.Marks$ or fx.Outer$Inner. */
  def symbolsForClass(ix: SemanticIndex, className: String): Vector[String] =
    val isObject = className.endsWith("$")
    val parts = className.stripSuffix("$").split('.').toVector
    val pkg = if parts.size > 1 then parts.init.mkString("/") + "/" else ""
    val nested = parts.last.split('$').filter(_.nonEmpty).toVector
    val last = nested.size - 1
    nested.zipWithIndex.foldLeft(Vector(pkg)) { case (prefixes, (n, idx)) =>
      val ends = if idx == last then (if isObject then Vector(".") else Vector("#")) else Vector(".", "#")
      for p <- prefixes; e <- ends yield p + n + e
    }.filter(s => ix.info(s).exists(i => classKinds(i.kind)))

  // ---- members --------------------------------------------------------------------------------------------------

  private def typeRefSymbols(t: sdb.Type): Vector[String] = t match
    case r: sdb.TypeRef => Vector(r.symbol)
    case a: sdb.AnnotatedType => typeRefSymbols(a.tpe)
    case w: sdb.WithType => w.types.toVector.flatMap(typeRefSymbols)
    case _ => Vector.empty

  private def parentSymbols(cs: sdb.ClassSignature): Vector[String] = cs.parents.toVector.flatMap(typeRefSymbols)

  private def shortName(symbol: String): String =
    symbol.stripSuffix("#").stripSuffix(".").split("[/.#]").lastOption.getOrElse(symbol)

  private def toMember(ix: SemanticIndex, symtab: PrinterSymtab, i: sdb.SymbolInformation, origin: Option[String]): Option[Member] =
    val n = i.displayName
    val hidden = n.contains('$') || n.matches("_\\d+") || boilerplate(n) || isPrivate(i)
    val sig = Try(sdb.Print.signature(Format.Compact, i.signature, symtab)).getOrElse("")
    val ret = i.signature match
      case m: sdb.MethodSignature => Try(sdb.Print.tpe(Format.Compact, m.returnType, symtab)).getOrElse("")
      case v: sdb.ValueSignature => Try(sdb.Print.tpe(Format.Compact, v.tpe, symtab)).getOrElse("")
      case _ => ""
    // "=> T" is a parameterless def: print it as ": T"
    val tail = sig.replaceFirst("^(\\[.*\\])?=>\\s*", "$1: ") match
      case s if s.startsWith("(") || s.startsWith("[") || s.startsWith(":") => s
      case s => ": " + s
    if hidden then None
    else i.kind match
      case Kind.CONSTRUCTOR => if sig.startsWith("(): ") then None else Some(Member("new", "new", sig, ret, origin))
      case Kind.METHOD | Kind.FIELD | Kind.MACRO =>
        val word =
          if has(i, Property.GIVEN) then "given"
          else if has(i, Property.VAR) then "var"
          else if has(i, Property.VAL) && has(i, Property.LAZY) then "lazy val"
          else if has(i, Property.VAL) then "val"
          else "def"
        Some(Member(word, n, tail, ret, origin))
      case Kind.TYPE =>
        Some(Member("type", n, if sig.startsWith("[") then sig else if sig.isEmpty then "" else " " + sig, "", origin))
      case Kind.CLASS => Some(Member("class", n, "", "", origin))
      case Kind.TRAIT | Kind.INTERFACE => Some(Member("trait", n, "", "", origin))
      case Kind.OBJECT => Some(Member("object", n, "", "", origin))
      case _ => None

  private def declaredMembers(ix: SemanticIndex, symtab: PrinterSymtab, cs: sdb.ClassSignature, origin: Option[String]): Vector[Member] =
    cs.declarations.toVector.flatMap(_.symlinks).flatMap(ix.info).flatMap(toMember(ix, symtab, _, origin))

  /** Project parents in breadth-first order, and the library parents that the index cannot expand. */
  def parentWalk(ix: SemanticIndex, start: sdb.ClassSignature): (Vector[sdb.SymbolInformation], Vector[String]) =
    @annotation.tailrec
    def go(queue: List[String], seen: Set[String], infos: Vector[sdb.SymbolInformation], library: Vector[String])
        : (Vector[sdb.SymbolInformation], Vector[String]) =
      queue match
        case Nil => (infos, library)
        case s :: rest if seen(s) => go(rest, seen, infos, library)
        case s :: rest =>
          ix.info(s).filter(i => classKinds(i.kind)) match
            case Some(i) => i.signature match
              case cs: sdb.ClassSignature => go(rest ++ parentSymbols(cs), seen + s, infos :+ i, library)
              case _ => go(rest, seen + s, infos, library)
            case None => go(rest, seen + s, infos, if noiseParents(s) then library else library :+ shortName(s))
    go(parentSymbols(start).toList, Set.empty, Vector.empty, Vector.empty)

  def describeSymbol(ix: SemanticIndex, symbol: String): Option[Described] =
    val symtab = symtabOf(ix)
    ix.info(symbol).flatMap(i => i.signature match
      case cs: sdb.ClassSignature =>
        val declared = declaredMembers(ix, symtab, cs, None).distinctBy(_.key)
        val (parents, library) = parentWalk(ix, cs)
        val inherited = parents.foldLeft((Vector.empty[Member], declared.map(_.key).toSet)) { case ((acc, seen), p) =>
          p.signature match
            case pcs: sdb.ClassSignature =>
              val fresh = declaredMembers(ix, symtab, pcs, Some(p.displayName)).filter(m => m.word != "new" && !seen(m.key)).distinctBy(_.key)
              (acc ++ fresh, seen ++ fresh.map(_.key))
            case _ => (acc, seen)
        }._1
        val mark = if symbol.endsWith("#") then "#" else "."
        Some(Described(i.displayName + mark, declared, inherited, library.distinct))
      case _ => None)

  // ---- filtering, pagination, rendering -------------------------------------------------------------------------

  def matcher(filter: String): Member => Boolean =
    if filter.isEmpty then _ => true
    else if filter.startsWith(":") then
      val rx = Try(filter.drop(1).r).toOption
      m => m.ret.nonEmpty && rx.fold(m.ret.contains(filter.drop(1)))(_.findFirstIn(m.ret).isDefined)
    else
      val rx = Try(filter.r).toOption
      m => rx.fold(m.name.contains(filter))(_.findFirstIn(m.name).isDefined)

  private final case class Rendered(header: String, lines: Vector[String], extName: String)

  private def render(ix: SemanticIndex, symbols: Vector[String], filter: String, inherited: Boolean, name: String = ""): Rendered =
    val described = symbols.flatMap(s => describeSymbol(ix, s).map(s -> _))
    val keep = matcher(filter)
    val multi = described.size > 1
    val parts = described.map { (s, d) =>
      val prefix = if multi && s.endsWith(".") then d.title.stripSuffix(".") + "." else ""
      val decl = d.declared.filter(keep)
      val inh = if inherited then d.inherited.filter(keep) else Vector.empty
      (d, decl.map(_.text(prefix)), inh.map(m => m.text(prefix) + m.origin.fold("")(o => s"  // $o")))
    }
    val declared = parts.map(_._2.size).sum
    val inheritedCount = parts.map(_._3.size).sum
    val library = parts.flatMap(_._1.library).distinct
    // the extension section: implicit and imported scope (Extensions); declared-only views leave it out
    val extName = symbols.find(_.endsWith("#")).orElse(symbols.headOption).fold(name)(qualifiedName(ix, _))
    val extLines = if inherited then Extensions.section(ix, extName).filter(l => keep(l.member)) else Vector.empty
    val counts = (if inherited then s"$declared declared, $inheritedCount inherited" else s"$declared declared") +
      (if extLines.isEmpty then "" else s", ${extLines.size} ext")
    val libraryNote = if library.isEmpty then "" else s" +lib: ${library.mkString(", ")}"
    val filterNote = if filter.isEmpty then "" else s" filter=$filter"
    Rendered(s"${parts.map(_._1.title).mkString(" + ")}  ($counts)$filterNote$libraryNote",
      parts.flatMap((_, decl, inh) => decl ++ inh) ++ extLines.map(_.text), extName)

  /** Every member line of the described symbols, unpaginated; pages concatenate to exactly this. */
  def entries(ix: SemanticIndex, symbols: Vector[String], filter: String = "", inherited: Boolean = true): Vector[String] =
    render(ix, symbols, filter, inherited).lines

  /** The shortest name that resolves to the same type: the simple name when it is not ambiguous, else the qualified one. */
  def footerName(ix: SemanticIndex, full: String): String =
    val simple = full.split('.').last
    resolve(ix, simple) match
      case Resolution.Found(syms) if syms.exists(s => qualifiedName(ix, s) == full) => simple
      case _ => full

  def paginate(header: String, all: Vector[String], page: Int, call: Int => String, lastPageNote: Vector[String] = Vector.empty): String =
    val p = math.max(1, page)
    val shown = all.slice((p - 1) * PageSize, p * PageSize)
    val remaining = all.size - p * PageSize
    val body =
      if all.isEmpty then Vector("(no members)")
      else if shown.isEmpty then Vector(s"(page $p is past the end: ${all.size} entries, ${(all.size + PageSize - 1) / PageSize} pages)")
      else shown
    val footer = if remaining > 0 then Vector(s"… +$remaining  ${call(p + 1)}") else if shown.nonEmpty || all.isEmpty then lastPageNote else Vector.empty
    (header +: (body ++ footer)).mkString("\n")

  def callText(fn: String, arg: String, filter: String, inherited: Boolean)(page: Int): String =
    val extras = (if filter.isEmpty then "" else s", filter = ${lit(filter)}") + s", page = $page" +
      (if inherited then "" else ", inherited = false")
    s"$fn(${lit(arg)}$extras)"

  private def describeResolved(ix: SemanticIndex, symbols: Vector[String], fn: String, arg: String, filter: String, page: Int, inherited: Boolean): String =
    val r = render(ix, symbols, filter, inherited)
    paginate(r.header, r.lines, page, callText(fn, arg, filter, inherited), if inherited then Vector(Extensions.footer(footerName(ix, r.extName))) else Vector.empty)

  def byName(ix: SemanticIndex, name: String, filter: String = "", page: Int = 1, inherited: Boolean = true): String =
    resolve(ix, name) match
      case Resolution.Missing =>
        LibraryTypes.byName(name, filter, page, inherited, Extensions.section(ix, name).filter(_ => inherited))
          .getOrElse(s"no class, trait or object matching ${lit(name)} in the SemanticDB index or on the REPL classpath")
      case Resolution.Found(symbols) => describeResolved(ix, symbols, "describe", name, filter, page, inherited)
      case Resolution.Ambiguous(symbols) =>
        val lines = symbols.map(s => s"describeSym(${lit(s)})")
        paginate(s"${lit(name)} matches ${symbols.size} types; pick one", lines, page, callText("describe", name, "", true))

  def bySymbols(ix: SemanticIndex, symbols: String, filter: String = "", page: Int = 1, inherited: Boolean = true): String =
    val syms = symbols.split("\\s+").toVector.filter(_.nonEmpty).filter(s => ix.info(s).isDefined)
    if syms.isEmpty then s"no symbol ${lit(symbols)} in the SemanticDB index"
    else describeResolved(ix, syms, "describeSym", syms.mkString(" "), filter, page, inherited)

  /** Project types by SemanticDB symbol; any other runtime class (library or REPL-defined) through its static view. */
  def byClass(ix: SemanticIndex, className: String, filter: String = "", page: Int = 1, inherited: Boolean = true, runtime: Option[Class[?]] = None): String =
    val syms = symbolsForClass(ix, className)
    if syms.isEmpty then
      runtime.flatMap(LibraryTypes.byClass(_, filter, page, inherited, Extensions.section(ix, _)))
        .getOrElse(s"no indexed or library type for runtime class $className")
    else describeResolved(ix, syms, "describeSym", syms.mkString(" "), filter, page, inherited)

  // ---- nearest names, for compile-error hints ------------------------------------------------------------------

  def levenshtein(a: String, b: String): Int =
    b.foldLeft((0 to a.length).toVector) { (previous, cb) =>
      a.zipWithIndex.foldLeft(Vector(previous.head + 1)) { case (row, (ca, i)) =>
        row :+ math.min(math.min(row.last + 1, previous(i + 1) + 1), previous(i) + (if ca == cb then 0 else 1))
      }
    }.last

  private def distance(wrong: String, candidate: String): Int =
    val w = wrong.toLowerCase
    val c = candidate.toLowerCase
    val base = levenshtein(w, c)
    if w.nonEmpty && (c.startsWith(w) || w.startsWith(c) || c.contains(w)) then math.max(0, base - 2) else base

  def nearest(wrong: String, candidates: Seq[String], n: Int = 5, maxDistance: Int = Int.MaxValue): Vector[String] =
    candidates.distinct.map(c => c -> distance(wrong, c)).filter(_._2 <= maxDistance)
      .sortBy((c, d) => (d, c)).take(n).map(_._1).toVector

  /** The members of the named type nearest to a wrong member name: project types from the index, library types
    * (also tuples, generics such as Vector[X]) from TASTy or reflection; empty when neither knows the type. */
  def near(ix: SemanticIndex, typeName: String, wrong: String, n: Int = 5, objectSide: Boolean = false): String =
    tupleHint(ix, typeName, wrong, n).getOrElse {
      val members = nearMembers(ix, typeName, wrong, n, objectSide)
      // extension methods in the implicit and imported scopes (and on the classpath once scanned) with a near name
      val ext = if objectSide || members.startsWith("Unit has no members") then Vector.empty else Extensions.nearLines(ix, typeName, wrong)
      if ext.isEmpty then members
      else if members.isEmpty then s"extension methods of ${LibraryTypes.shorten(typeName.trim)} near ${lit(wrong)}:\n${ext.mkString("\n")}"
      else (members.linesIterator.take(1) ++ ext ++ members.linesIterator.drop(1)).mkString("\n")
    }

  /** The member lines of a library type as describe lists them, extension section included (pages concatenate to this). */
  def libraryEntries(ix: SemanticIndex, name: String, filter: String = "", inherited: Boolean = true): Vector[String] =
    LibraryTypes.entries(name, filter, inherited, if inherited then Extensions.section(ix, name) else Vector.empty)

  /** Members (declared, then inherited) of a project or library type given as text; None when neither knows it. */
  def membersByText(ix: SemanticIndex, typeName: String, objectSide: Boolean = false): Option[Vector[Member]] =
    val head = LibraryTypes.parseType(typeName).map(_.head).getOrElse(typeName)
    resolve(ix, head) match
      case Resolution.Found(all) =>
        val side = all.filter(s => s.endsWith(".") == objectSide)
        Some((if side.nonEmpty then side else all).flatMap(s => describeSymbol(ix, s)).flatMap(d => d.declared ++ d.inherited).filter(_.word != "new"))
      case Resolution.Missing => LibraryTypes.membersOf(typeName, objectSide)
      case _ => None

  private val TupleHead = """scala\.Tuple\d+""".r

  /** A member called on a tuple that one of its elements has: "(String, Span) has no until; _2: Span does -> x._2.until".
    * Exact names win; otherwise the element members nearest to the wrong name. None when no element helps. */
  def tupleHint(ix: SemanticIndex, typeName: String, wrong: String, n: Int = 5): Option[String] =
    LibraryTypes.parseType(typeName).filter(t => TupleHead.matches(t.head) && !wrong.matches("_\\d+")).flatMap { tuple =>
      val elements = tuple.args.zipWithIndex.map((a, i) => (i + 1, a, membersByText(ix, a).getOrElse(Vector.empty)))
      val shown = LibraryTypes.shorten(typeName.trim)
      def render(hits: Vector[(Int, String, Vector[Member])], names: Vector[String]): String =
        val fixes = hits.flatMap((i, _, ms) => names.filter(nm => ms.exists(_.name == nm)).map(nm => s"x._$i.$nm"))
        val owners = hits.map((i, a, _) => s"_$i: ${LibraryTypes.shorten(a)}").mkString(", ")
        val sigs = hits.flatMap((_, _, ms) => names.flatMap(nm => ms.filter(_.name == nm).map(_.text("")).distinct.take(2)))
        val head = s"$shown has no $wrong; $owners ${if names == Vector(wrong) then "does" else "has near names"} → ${fixes.distinct.mkString(" or ")}"
        (head +: sigs.distinct.take(n)).mkString("\n")
      val exact = elements.filter(_._3.exists(_.name == wrong))
      if exact.nonEmpty then Some(render(exact, Vector(wrong)))
      else
        val maxD = math.max(1, wrong.length / 3)
        val near = elements.map((i, a, ms) => (i, a, ms, nearest(wrong, ms.map(_.name), 2, maxD))).filter(_._4.nonEmpty)
        if near.isEmpty then None
        else Some(render(near.map((i, a, ms, _) => (i, a, ms)), near.flatMap(_._4).distinct.take(n)))
    }

  private def nearMembers(ix: SemanticIndex, typeName: String, wrong: String, n: Int, objectSide: Boolean): String =
    val head = LibraryTypes.parseType(typeName).map(_.head).getOrElse(typeName)
    resolve(ix, head) match
      case Resolution.Found(all) =>
        // the receiver of the error is either the object or the class side; fall back to both when that side is absent
        val side = all.filter(s => s.endsWith(".") == objectSide)
        val symbols = if side.nonEmpty then side else all
        val members = symbols.flatMap(s => describeSymbol(ix, s)).flatMap(d => d.declared ++ d.inherited).filter(_.word != "new")
        val names = members.map(_.name)
        val close = nearest(wrong, names, n, maxDistance = math.max(3, wrong.length / 2))
        val closest = if close.nonEmpty then close else nearest(wrong, names, n)
        val lines = closest.flatMap(c => members.filter(_.name == c).map(_.text("")).distinct)
        if lines.isEmpty then "" else s"members of $typeName near ${lit(wrong)}:\n${lines.mkString("\n")}"
      case Resolution.Missing => LibraryTypes.near(typeName, wrong, n, objectSide)
      case _ => ""

  /** The bound names and indexed declarations nearest to an unknown name; empty when nothing is close. */
  def nearNames(ix: SemanticIndex, wrong: String, bound: Seq[String], n: Int = 5): String =
    val indexed = ix.symbols.valuesIterator
      .filter(i => ix.isGlobal(i.symbol) && !ix.isPackage(i.symbol) && !i.displayName.contains('$') && !i.displayName.startsWith("<"))
      .map(i => i.displayName -> (ix.owner(i.symbol) match
        case o if o.isEmpty || ix.isPackage(o) => i.displayName
        case o => s"${ix.displayName(o)}.${i.displayName}")).toVector
    val labels = (bound.map(b => b -> b) ++ indexed).groupMap(_._1)(_._2).view.mapValues(_.distinct.head).toMap
    val close = nearest(wrong, labels.keys.toSeq, n, maxDistance = math.max(2, wrong.length / 2))
    // an unknown package prefix means the project classes are not on the REPL classpath: no name is the fix
    val isPackage = ix.symbols.valuesIterator.exists(i => ix.isPackage(i.symbol) && i.displayName == wrong)
    if close.isEmpty || isPackage then "" else s"names near ${lit(wrong)}: ${close.map(labels).mkString(", ")}"