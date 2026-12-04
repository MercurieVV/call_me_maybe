import com.github.mercurievv.scalasemantic.analysis.Analyzer
import com.github.mercurievv.scalasemantic.model.InputTypes.{MethodOrTermSymbol, PositiveInt, SemanticDbSymbol, TypeSymbol}
import com.github.mercurievv.scalasemantic.semanticdb.SemanticIndex
import scala.meta.internal.metap.PrinterSymtab
import scala.meta.internal.semanticdb as sdb
import scala.meta.internal.semanticdb.SymbolInformation.{Kind, Property}
import scala.meta.metap.Format
import scala.util.Try
import io.circe.Json

// Answer-shaped code-navigation queries over the SemanticDB index (typed footprint plan H1/H2).
// Analysis comes from scalasemantic-analysis (Analyzer: findUsages, findSymbol, classHierarchy, methodOrTermSignature); this layer keeps
// name resolution, enclosing definitions, hand-off edges, compact printing, Qr filters and footers. Pure over a SemanticIndex plus two injected capabilities (path rewriting, source lines for indentation), so it is tested
// against a compiled fixture (tests/QueryTests.scala) without a REPL. repl-init.scala exposes the Nav methods as top-level defs.
// Output rule: one short line per item, repo-relative path:line, no source text, a "+N more: <exact next call>" footer when capped.

trait Scoped:
  def isTest: Boolean
  def module: String

/** a result row as a JSON object (Qr.json): the same fields as the text line, `at` as "path:line". */
trait Row:
  def row: Json

def jobj(fields: (String, Json)*): Json = Json.obj(fields*)
def jstr(s: String): Json = Json.fromString(s)
def jint(i: Int): Json = Json.fromInt(i)

final case class At(path: String, line: Int) extends Scoped:
  override def toString: String = s"$path:$line"
  def js: Json = jstr(toString)
  def isTest: Boolean = QueryPaths.isTestPath(path)
  def module: String = QueryPaths.moduleOf(path)

object QueryPaths:
  private val testDirs = Set("test", "tests", "it")
  private val moduleStops = Set("src", "test", "tests", "main", "it")
  /** test sources: a test directory before src (mill: ui/common/test/src) or right after it (sbt: P/src/test/scala). */
  def isTestPath(path: String): Boolean =
    val dirs = path.split('/').toVector.dropRight(1)
    val src = dirs.indexOf("src")
    val before = if src >= 0 then dirs.take(src) else dirs
    val after = if src >= 0 then dirs.slice(src + 1, src + 2) else Vector.empty
    (before ++ after).exists(testDirs)
  /** the module directory: the path up to the first src/test/main segment (ui/common/test/src/... -> ui/common). */
  def moduleOf(path: String): String =
    val dirs = path.split('/').toVector.dropRight(1)
    val cut = dirs.indexWhere(moduleStops)
    val mod = (if cut >= 0 then dirs.take(cut) else dirs).mkString("/")
    if mod.isEmpty then "." else mod

/** A query result: typed items, printed as one line each. Behaves as an immutable IndexedSeq of all items (chain .map/.filter/.size on it);
  * toString prints at most shown lines plus a footer that names the exact next call. */
final class Qr[+A](val items: Vector[A], val title: String = "", val note: String = "", val shown: Int = 30, val call: Int => String = n => s".show($n)")
    extends scala.collection.immutable.AbstractSeq[A] with scala.collection.immutable.IndexedSeq[A]:
  def apply(i: Int): A = items(i)
  def length: Int = items.length
  /** the same result printing n lines */
  def show(n: Int): Qr[A] = new Qr(items, title, note, n, call)
  def all: Qr[A] = show(math.max(items.length, 1))
  private def moreLine: Option[String] =
    val more = items.size - shown
    if more > 0 then Some(s"+$more more: ${call(math.min(items.size, math.max(shown * 4, shown + 50)))}") else None
  /** The shown rows as one compact JSON array (the row fields, `at` as "path:line"), for the program that reads it next; `.all.json` for every row.
    * A capped list adds the "+N more" line and an ambiguity or empty-result note adds that line, after the array. */
  def json(using ev: A <:< Row): String =
    (Vector(Json.arr(items.take(shown).map(a => ev(a).row)*).noSpaces) ++ moreLine ++ Option.when(note.nonEmpty)(note)).mkString("\n")
  def filterQ(p: A => Boolean): Qr[A] = new Qr(items.filter(p), title, note, shown, n => s".show($n)")
  override def toString: String =
    val body = if items.isEmpty && note.isEmpty then Vector("(none)") else items.take(shown).map(_.toString)
    val footer = moreLine.toVector
    ((if title.isEmpty then Vector.empty[String] else Vector(title)) ++ body ++ footer ++ (if note.isEmpty then Vector.empty[String] else Vector(note))).mkString("\n")

extension [A <: Scoped](q: Qr[A])
  /** only items in main sources / only items in test sources */
  def main: Qr[A] = q.filterQ(!_.isTest)
  def test: Qr[A] = q.filterQ(_.isTest)
  /** item counts per module, split main/test */
  def byModule: Qr[ModuleTally] =
    new Qr(q.items.groupBy(_.module).toVector.sortBy(_._1).map((m, xs) => ModuleTally(m, xs.count(!_.isTest), xs.count(_.isTest))), s"${q.size} items by module", "", 40)

final case class ModuleTally(module: String, mainCount: Int, testCount: Int) extends Row:
  def row: Json = jobj("module" -> jstr(module), "main" -> jint(mainCount), "test" -> jint(testCount))
  override def toString: String = s"$module main=$mainCount test=$testCount"

final case class Sig(text: String) extends Row:
  def row: Json = jobj("sig" -> jstr(text))
  override def toString: String = text
final case class Def(name: String, kind: String, at: At) extends Scoped with Row:
  def row: Json = jobj("name" -> jstr(name), "kind" -> jstr(kind), "at" -> at.js)
  override def toString: String = s"$kind $name  $at"
  def isTest: Boolean = at.isTest
  def module: String = at.module
final case class Case(name: String, params: String, at: At) extends Scoped with Row:
  def row: Json = jobj("name" -> jstr(name), "params" -> jstr(params), "at" -> at.js)
  override def toString: String = if params.isEmpty then name else s"$name($params)"
  def isTest: Boolean = at.isTest
  def module: String = at.module
final case class Field(name: String, tpe: String) extends Row:
  def row: Json = jobj("name" -> jstr(name), "type" -> jstr(tpe))
  override def toString: String = s"$name: $tpe"
final case class Caller(at: At, encl: String, target: String, depth: Int, showTarget: Boolean, enclSymbol: String) extends Scoped with Row:
  def row: Json = jobj("at" -> at.js, "in" -> jstr(encl), "target" -> jstr(target), "depth" -> jint(depth))
  override def toString: String =
    val in = if encl.isEmpty then "(top level)" else encl
    val tail = if depth > 1 then s"  [d$depth -> $target]" else if showTarget then s"  -> $target" else ""
    s"$at in $in$tail"
  def isTest: Boolean = at.isTest
  def module: String = at.module
final case class Step(at: At, encl: String, calls: String, dispatch: Boolean, via: String = "") extends Scoped with Row:
  def row: Json = jobj("at" -> at.js, "in" -> jstr(encl), "calls" -> jstr(calls), "dispatch" -> Json.fromBoolean(dispatch), "via" -> jstr(via))
  override def toString: String =
    s"$at in $encl -> $calls" + (if dispatch then "  (override dispatch)" else "") + (if via.isEmpty then "" else s"  (data hand-off: $via built here, matched or read there)")
  def isTest: Boolean = at.isTest
  def module: String = at.module
final case class RefCount(module: String, isTest: Boolean, typeRefs: Int, termRefs: Int, imports: Int) extends Scoped with Row:
  def row: Json = jobj("module" -> jstr(module), "scope" -> jstr(if isTest then "test" else "main"), "type" -> jint(typeRefs), "term" -> jint(termRefs), "total" -> jint(total), "imports" -> jint(imports))
  def total: Int = typeRefs + termRefs
  override def toString: String =
    val scope = if isTest then "test" else "main"
    s"$module [$scope] type=$typeRefs term=$termRefs total=$total" + (if imports > 0 then s" (imports in total: $imports)" else "")
final case class TestHit(path: String, counts: Vector[(String, Int)], firstLine: Int) extends Scoped with Row:
  def row: Json = jobj("path" -> jstr(path), "counts" -> Json.obj(counts.map((n, c) => n -> jint(c))*), "line" -> jint(firstLine))
  def at: At = At(path, firstLine)
  override def toString: String = s"$path  ${counts.map((n, c) => s"$n=$c").mkString(" ")}"
  def isTest: Boolean = at.isTest
  def module: String = at.module
final case class Sub(name: String, kind: String, at: Option[At], depth: Int) extends Scoped with Row:
  def row: Json = jobj("name" -> jstr(name), "kind" -> jstr(kind), "at" -> at.fold(Json.Null)(_.js), "depth" -> jint(depth))
  override def toString: String = s"$kind $name" + at.fold("")(a => s"  $a") + (if depth > 1 then s"  [d$depth]" else "")
  def isTest: Boolean = at.exists(_.isTest)
  def module: String = at.fold(".")(_.module)

object Nav:
  def apply(ix: SemanticIndex, pathOf: String => String = identity, sourceLines: String => Option[Vector[String]] = _ => None): Nav =
    new Nav(ix, pathOf, sourceLines, Analyzer(ix, None, None))
  def apply(ix: SemanticIndex, pathOf: String => String, sourceLines: String => Option[Vector[String]], analyzer: Analyzer): Nav =
    new Nav(ix, pathOf, sourceLines, analyzer)

/** Query functions over one index. pathOf rewrites a SemanticDB uri to the path shown; sourceLines (by shown path) feeds indentation. */
final class Nav(val ix: SemanticIndex, pathOf: String => String, sourceLines: String => Option[Vector[String]], analyzer: Analyzer):
  /** Analyzer.findUsages for one global symbol: (definition sites, reference sites) as (path, 1-based line, column), distinct. */
  private def usages(sym: String): (Vector[(String, Int, Int)], Vector[(String, Int, Int)]) =
    SemanticDbSymbol.from(sym).fold(_ => (Vector.empty, Vector.empty), s =>
      val u = analyzer.findUsages(s)
      def at(l: com.github.mercurievv.scalasemantic.model.Location) = (pathOf(l.uri), l.range.start.line + 1, l.range.start.character)
      (u.definitions.toVector.map(at).distinct, u.references.toVector.map(at).distinct))
  private def isImport(path: String, line: Int): Boolean =
    sourceLines(path).flatMap(_.lift(line - 1)).exists(t => t.trim.startsWith("import ") || t.trim.startsWith("export "))
  private val symtab: PrinterSymtab = new PrinterSymtab:
    def info(symbol: String): Option[sdb.SymbolInformation] = ix.info(symbol)

  private val typeKinds: Set[Kind] = Set(Kind.CLASS, Kind.TRAIT, Kind.INTERFACE, Kind.OBJECT, Kind.PACKAGE_OBJECT)
  private val frameKinds: Set[Kind] = typeKinds + Kind.METHOD + Kind.FIELD + Kind.MACRO
  private val nameKinds: Set[Kind] = frameKinds + Kind.TYPE

  private def lit(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  private def has(i: sdb.SymbolInformation, p: Property): Boolean = (i.properties & p.value) != 0
  private def isTypeLike(s: String): Boolean = ix.info(s).exists(i => typeKinds(i.kind))

  /** dotted owner path without the synthetic package objects (fx.Marks.add) */
  private def qname(s: String): String = TypeDescription.qualifiedName(ix, s)
  /** the last two non-package names: Marks.add */
  private def shortName(s: String): String =
    ix.ownerChain(s).filterNot(o => ix.isPackage(o) || o.endsWith("$package.") || o.endsWith("/package.")).map(ix.displayName).filter(_.nonEmpty).takeRight(2).mkString(".")

  private def kindWord(i: sdb.SymbolInformation): String = i.kind match
    case Kind.CLASS if has(i, Property.ENUM) && has(i, Property.CASE) => "case"
    case Kind.CLASS if has(i, Property.ENUM) => "enum"
    case Kind.CLASS if has(i, Property.CASE) => "case class"
    case Kind.CLASS => "class"
    case Kind.TRAIT | Kind.INTERFACE => "trait"
    case Kind.OBJECT | Kind.PACKAGE_OBJECT => "object"
    case Kind.METHOD => if has(i, Property.ENUM) then "case" else "def"
    case Kind.FIELD => if has(i, Property.ENUM) then "case" else if has(i, Property.VAR) then "var" else "val"
    case Kind.TYPE => "type"
    case Kind.CONSTRUCTOR => "new"
    case _ => i.kind.toString.toLowerCase

  // ---- occurrences with their enclosing definition ---------------------------------------------------------------

  private final case class Site(path: String, line: Int, col: Int, sym: String, isDef: Boolean, encl: String, imp: Boolean)
  private final case class Frame(indent: Int, line: Int, sym: String, typeLike: Boolean)

  /** Every occurrence in document order with the nearest enclosing global definition (class, object, def, val), found from the
    * definition occurrences and the indentation of their lines: a definition ends where a line at its indent or less starts. */
  private def sitesOf(doc: sdb.TextDocument): Vector[Site] =
    val path = pathOf(doc.uri)
    val lines = sourceLines(path)
    def lineText(n: Int): Option[String] = lines.flatMap(_.lift(n))
    val occs = doc.occurrences.filter(_.range.isDefined).sortBy(o => (o.range.get.startLine, o.range.get.startCharacter))
    occs.foldLeft((List.empty[Frame], Vector.empty[Site])) { case ((stack0, acc), o) =>
      val r = o.range.get
      val isDef = o.role == sdb.SymbolOccurrence.Role.DEFINITION
      val text = lineText(r.startLine)
      val indent = text.fold(r.startCharacter)(_.takeWhile(_ == ' ').length)
      val info = if isDef && !ix.isLocal(o.symbol) then ix.info(o.symbol) else None
      val frame = info.filter(i => frameKinds(i.kind))
      // a definition ends the frames at its indent or deeper; any other occurrence only those strictly deeper, and those at its indent
      // unless the line continues a header (a closing paren of a parameter list at the def's own indent)
      val continuation = text.forall(t => t.trim.headOption.exists(c => ")]}:=.,".contains(c)) || t.trim.startsWith("extends ") || t.trim.startsWith("with "))
      val stack = stack0.dropWhile { f =>
        f.line != r.startLine && (if frame.isDefined then f.indent >= indent else f.indent > indent || (f.indent == indent && !continuation))
      }
      val sameLineType = stack.headOption.exists(f => f.line == r.startLine && f.typeLike)
      val imp = text.exists(t => t.trim.startsWith("import ") || t.trim.startsWith("export "))
      val site = Site(path, r.startLine + 1, r.startCharacter, o.symbol, isDef, stack.headOption.fold("")(_.sym), imp)
      val next = frame.filterNot(_ => sameLineType).fold(stack)(i => Frame(indent, r.startLine, o.symbol, typeKinds(i.kind)) :: stack)
      (next, acc :+ site)
    }._2

  private lazy val perDoc: Vector[(sdb.TextDocument, Vector[Site])] = ix.documents.distinctBy(_.uri).map(d => d -> sitesOf(d))
  private lazy val sites: Vector[Site] = perDoc.flatMap(_._2)
  private lazy val bySymbol: Map[String, Vector[Site]] = sites.groupBy(_.sym)

  private def defAt(sym: String): Option[At] =
    usages(sym)._1.sortBy((p, l, _) => (QueryPaths.isTestPath(p), p, l)).headOption.map((p, l, _) => At(p, l))

  // ---- names -----------------------------------------------------------------------------------------------------

  private def nameable(i: sdb.SymbolInformation): Boolean =
    ix.isGlobal(i.symbol) && !ix.isPackage(i.symbol) && nameKinds(i.kind) && !i.displayName.contains('$') && !i.displayName.startsWith("<")
  private val allNames = PositiveInt.from(Int.MaxValue, "limit").toOption.get
  /** Definitions whose qualified name is w or ends with .w: Analyzer.findSymbol on the last segment, narrowed to this layer's name rules. */
  private def named(w: String): Vector[(sdb.SymbolInformation, String)] =
    val last = w.split('.').last
    analyzer.findSymbol(last, allNames, exact = true).toVector.flatMap(r => ix.info(r.symbol)).filter(i => i.displayName == last && nameable(i))
      .map(i => i -> qname(i.symbol)).distinct
  private def allDisplayNames: Vector[String] = ix.symbols.valuesIterator.filter(nameable).map(_.displayName).toVector

  private enum Res:
    case Found(symbols: Vector[String], label: String)
    case Failed(message: String)

  /** A short name, Owner.member, a qualified name or a full SemanticDB symbol. Several matching names give one candidate line. */
  private def resolve(name0: String): Res =
    val name = name0.trim
    if name.isEmpty then Res.Failed("empty name")
    else if ix.info(name).isDefined then Res.Found(Vector(name), shortName(name))
    else
      val w = name.replace('#', '.').replace('/', '.').stripSuffix(".")
      val cands = named(w)
      val exact = cands.filter(_._2 == w)
      val hits0 = if exact.nonEmpty then exact else cands.filter(_._2.endsWith("." + w))
      val typed = hits0.filter(h => typeKinds(h._1.kind))
      val hits = if !w.contains('.') && typed.nonEmpty then typed else hits0
      val groups = hits.groupBy(_._2)
      if hits.isEmpty then
        val near = TypeDescription.nearest(w.split('.').last, allDisplayNames, 5, math.max(2, w.length / 2))
        Res.Failed(s"no symbol matches ${lit(name)}" + (if near.isEmpty then "" else s"; nearest: ${near.mkString(", ")}"))
      else if groups.size == 1 then
        val syms = hits.map(_._1.symbol).sortBy(s => (if s.endsWith("#") then 0 else 1, s))
        Res.Found(syms, shortName(syms.head))
      else
        val cands = groups.toVector.sortBy(_._1).map((q, hs) => s"$q (${kindWord(hs.head._1)})")
        Res.Failed(s"${lit(name)} is ambiguous (${groups.size}): ${cands.take(8).mkString(" | ")}${if cands.size > 8 then " | ..." else ""}; pass Owner.member or a full symbol")

  private def empty[A](note: String): Qr[A] = new Qr(Vector.empty, "", note)

  private def withSyms[A](name: String)(f: (Vector[String], String) => Qr[A]): Qr[A] = resolve(name) match
    case Res.Found(syms, label) => f(syms, label)
    case Res.Failed(m) => empty(m)

  private def constructors(typeSym: String): Vector[String] =
    ix.info(typeSym).map(_.signature) match
      case Some(cs: sdb.ClassSignature) => cs.declarations.toVector.flatMap(_.symlinks).filter(m => ix.info(m).exists(_.kind == Kind.CONSTRUCTOR))
      case _ => Vector.empty

  private def declared(sym: String): Vector[String] = ix.info(sym).map(_.signature) match
    case Some(cs: sdb.ClassSignature) => cs.declarations.toVector.flatMap(_.symlinks)
    case _ => Vector.empty

  private def membersDeep(sym: String, depth: Int = 3): Vector[String] =
    declared(sym).flatMap(m => m +: (if depth > 0 && isTypeLike(m) then membersDeep(m, depth - 1) else Vector.empty))

  /** Every definition whose qualified name ends with the name, with its location: the candidates behind an ambiguous query. */
  def whereIs(name: String, show: Int = 30): Qr[Def] =
    val w = name.trim.replace('#', '.').replace('/', '.').stripSuffix(".")
    val hits = named(w).filter(h => h._2 == w || h._2.endsWith("." + w))
    val defs = hits.flatMap((i, q) => defAt(i.symbol).map(a => Def(q, kindWord(i), a))).distinct.sortBy(d => (d.name, d.at.path, d.at.line))
    if defs.isEmpty then empty(resolve(name) match { case Res.Failed(m) => m; case _ => s"no definition of ${lit(name)}" })
    else new Qr(defs, "", "", show, n => s"whereIs(${lit(name)}, show = $n)")

  // ---- members, cases, fields ------------------------------------------------------------------------------------

  /** Signatures of a type's declared members (inherited = true adds the parents'), or the overloads of one method. */
  def members(name: String, filter: String = "", inherited: Boolean = false, show: Int = 30): Qr[Sig] =
    withSyms(name) { (syms, label) =>
      val types = syms.filter(isTypeLike)
      val lines =
        if types.nonEmpty then TypeDescription.entries(ix, types, filter, inherited)
        else syms.flatMap(s => ix.info(s).flatMap(TypeDescription.memberOf(ix, symtab, _, None))).map(_.text("")).distinct
      val extra = (if filter.isEmpty then "" else s", filter = ${lit(filter)}") + (if inherited then ", inherited = true" else "")
      new Qr(lines.map(Sig(_)), s"$label  (${lines.size})", "", show, n => s"members(${lit(name)}$extra, show = $n)")
    }

  private def paramsOf(typeSym: String): Vector[Field] =
    val ctors = constructors(typeSym).flatMap(ix.info(_))
    val primary = ctors.find(c => has(c, Property.PRIMARY)).orElse(ctors.headOption)
    primary.flatMap(c => MethodOrTermSymbol.from(c.symbol).toOption).flatMap(analyzer.methodOrTermSignature).toVector
      .flatMap(_.parameterLists.flatMap(_.parameters)).map(p => Field(p.name, p.tpe))

  /** Constructor parameters (name: Type) of a class, case class or enum case, with where it is defined. */
  def fields(name: String, show: Int = 40): Qr[Field] =
    withSyms(name) { (syms, label) =>
      syms.find(s => s.endsWith("#") && isTypeLike(s)).orElse(syms.find(isTypeLike)) match
        case None => empty(s"${lit(name)} is not a class")
        case Some(t) =>
          val title = s"$label (${ix.info(t).fold("?")(kindWord)}) ${defAt(t).fold("")(_.toString)}".trim
          new Qr(paramsOf(t), title, "", show, n => s"fields(${lit(name)}, show = $n)")
    }

  /** The cases of an enum (Scala 3) or the direct subtypes of a sealed trait/class, with their parameters. */
  def enumCases(name: String, show: Int = 40): Qr[Case] =
    withSyms(name) { (syms, label) =>
      val owner = syms.find(s => s.endsWith("#") && ix.info(s).exists(i => has(i, Property.ENUM))).orElse(syms.find(_.endsWith("#")))
      val companion = owner.map(_.stripSuffix("#") + ".")
      val enumCaseSyms = companion.toVector.flatMap(declared).filter(c => ix.info(c).exists(i => has(i, Property.ENUM) && (i.kind == Kind.FIELD || i.kind == Kind.METHOD || i.kind == Kind.CLASS)))
      val caseSyms = if enumCaseSyms.nonEmpty then enumCaseSyms else owner.toVector.flatMap(childrenOf)
      val cases = caseSyms.flatMap { c =>
        ix.info(c).flatMap(i => defAt(c).map { a =>
          Case(i.displayName, if i.kind == Kind.CLASS then paramsOf(c).mkString(", ") else "", a)
        })
      }.sortBy(c => (c.at.path, c.at.line))
      val kind = if enumCaseSyms.nonEmpty then "enum" else "direct subtypes"
      new Qr(cases, s"$label ($kind, ${cases.size})", "", show, n => s"enumCases(${lit(name)}, show = $n)")
    }

  // ---- hierarchy -------------------------------------------------------------------------------------------------

  /** direct child type symbols of a type (Analyzer.classHierarchy: the indexed classes naming it as a parent), sorted */
  private def childrenOf(parent: String): Vector[String] =
    TypeSymbol.from(parent).toOption.flatMap(analyzer.classHierarchy(_)).fold(Vector.empty[String])(_.knownSubtypes.map(_.symbol).toVector)

  /** Direct (or, with transitive, all) subtypes and implementers of a type. */
  def subtypes(name: String, transitive: Boolean = true, show: Int = 30): Qr[Sub] =
    withSyms(name) { (syms, label) =>
      val starts = syms.filter(s => s.endsWith("#") && isTypeLike(s))
      @annotation.tailrec
      def go(frontier: Vector[String], seen: Set[String], acc: Vector[(String, Int)], d: Int): Vector[(String, Int)] =
        val next = frontier.flatMap(childrenOf).filterNot(seen).distinct
        if next.isEmpty || (!transitive && d >= 1) then acc
        else go(next, seen ++ next, acc ++ next.map(_ -> (d + 1)), d + 1)
      val subs = go(starts, starts.toSet, Vector.empty, 0).map((s, d) => Sub(qname(s), ix.info(s).fold("?")(kindWord), defAt(s), d))
      new Qr(subs, s"$label subtypes (${subs.size})", "", show, n => s"subtypes(${lit(name)}, transitive = $transitive, show = $n)")
    }

  /** Parents of a type, nearest first; library parents have no location. */
  def supertypes(name: String, show: Int = 30): Qr[Sub] =
    withSyms(name) { (syms, label) =>
      val start = syms.find(s => s.endsWith("#") && isTypeLike(s)).orElse(syms.find(isTypeLike))
      val parents = start.flatMap(s => ix.info(s)).map(_.signature) match
        case Some(cs: sdb.ClassSignature) =>
          val (infos, library) = TypeDescription.parentWalk(ix, cs)
          infos.map(i => Sub(qname(i.symbol), kindWord(i), defAt(i.symbol), 1)) ++ library.map(l => Sub(l, "library", None, 1))
        case _ => Vector.empty
      new Qr(parents, s"$label supertypes (${parents.size})", "", show, n => s"supertypes(${lit(name)}, show = $n)")
    }

  // ---- callers, references, tests --------------------------------------------------------------------------------

  private def scopeOk(scope: String): Option[String => Boolean] = scope match
    case "all" => Some(_ => true)
    case "main" => Some(p => !QueryPaths.isTestPath(p))
    case "test" => Some(QueryPaths.isTestPath)
    case _ => None

  /** Where a symbol is referenced, with the enclosing definition of each site (imports excluded); depth > 1 adds the callers of the
    * enclosing definitions. scope is all, main or test. A class name includes its constructors. */
  def callersOf(name: String, depth: Int = 1, scope: String = "all", show: Int = 30): Qr[Caller] =
    scopeOk(scope) match
      case None => empty(s"scope must be all, main or test, not ${lit(scope)}")
      case Some(ok) =>
        withSyms(name) { (syms, label) =>
          val targets = (syms ++ syms.filter(s => s.endsWith("#")).flatMap(constructors)).toSet
          val multi = syms.map(shortName).distinct.size > 1
          @annotation.tailrec
          def go(level: Set[String], seen: Set[String], acc: Vector[Caller], d: Int): Vector[Caller] =
            if level.isEmpty || d > depth then acc
            else
              val refs = level.toVector.flatMap(t => bySymbol.getOrElse(t, Vector.empty)).filter(s => !s.isDef && !s.imp && ok(s.path))
              val found = refs.map(s => Caller(At(s.path, s.line), if s.encl.isEmpty then "" else shortName(s.encl), shortName(s.sym), d, multi, s.encl))
                .distinctBy(c => (c.at, c.encl)).sortBy(c => (c.at.path, c.at.line))
              val next = found.map(_.enclSymbol).filter(_.nonEmpty).toSet -- seen
              go(next, seen ++ next, acc ++ found, d + 1)
          val callers = go(targets, targets, Vector.empty, 1)
          val extra = (if depth == 1 then "" else s", depth = $depth") + (if scope == "all" then "" else s", scope = ${lit(scope)}")
          new Qr(callers, s"$label callers (${callers.size})", "", show, n => s"callersOf(${lit(name)}$extra, show = $n)")
        }

  /** Reference counts per module, split main/test: type references (Foo#) against term references (companion or member), imports shown. */
  def refCounts(name: String, show: Int = 40): Qr[RefCount] =
    withSyms(name) { (syms, label) =>
      val refs = syms.toVector.flatMap(t => usages(t)._2.map((p, l, c) => (p, l, c, t))).distinctBy((p, l, c, _) => (p, l, c))
      val rows = refs.groupBy((p, _, _, _) => (QueryPaths.moduleOf(p), QueryPaths.isTestPath(p))).toVector.sortBy((k, _) => (k._1, k._2)).map { case ((m, t), ss) =>
        RefCount(m, t, ss.count(_._4.endsWith("#")), ss.count(!_._4.endsWith("#")), ss.count(s => isImport(s._1, s._2)))
      }
      val title = s"$label refs: type=${rows.map(_.typeRefs).sum} term=${rows.map(_.termRefs).sum} (main ${rows.filterNot(_.isTest).map(_.total).sum}, test ${rows.filter(_.isTest).map(_.total).sum})"
      new Qr(rows, title, "", show, n => s"refCounts(${lit(name)}, show = $n)")
    }

  /** Test files that reference any of the symbols (the type, its companion or the member named), with per-name reference counts. */
  def testsReferencing(names: Seq[String], show: Int = 40): Qr[TestHit] =
    val resolved = names.map(n => n -> resolve(n))
    val bad = resolved.collect { case (_, Res.Failed(m)) => m }
    val perName = resolved.collect { case (_, Res.Found(syms, label)) => label -> syms.toSet }
    val hits = perName.toVector.flatMap { (label, syms) =>
      syms.toVector.flatMap(s => usages(s)._2).filter((p, _, _) => QueryPaths.isTestPath(p))
        .distinct.map((p, l, _) => (p, label, l))
    }
    val rows = hits.groupBy(_._1).toVector.sortBy(_._1).map { (p, hs) =>
      TestHit(p, hs.groupBy(_._2).toVector.map((l, xs) => l -> xs.size).sortBy(_._1), hs.map(_._3).min)
    }
    val arg = names.map(lit).mkString("Seq(", ", ", ")")
    new Qr(rows, s"test files referencing ${perName.map(_._1).mkString(", ")} (${rows.size})", bad.mkString("; "), show, n => s"testsReferencing($arg, show = $n)")
  def testsReferencing(name: String, more: String*): Qr[TestHit] = testsReferencing(name +: more)

  // ---- call path ---------------------------------------------------------------------------------------------------

  /** A reference from one definition to another. via is empty for a call or reference; for a data hand-off it names the case class built
    * here and matched or read in the target. */
  private final case class Edge(to: String, path: String, line: Int, dispatch: Boolean, via: String = "", readPath: String = "", readLines: Vector[Int] = Vector.empty)
  private final case class Syn(path: String, line: Int, col: Int, sym: String, encl: String, extent: Option[(Int, Int, Int, Int)])
  private type Extent = (Int, Int, Int, Int)

  private def treeIds(t: sdb.Tree): Vector[String] = t match
    case i: sdb.IdTree => Vector(i.symbol)
    case a: sdb.ApplyTree => treeIds(a.function) ++ a.arguments.toVector.flatMap(treeIds)
    case a: sdb.TypeApplyTree => treeIds(a.function)
    case s: sdb.SelectTree => treeIds(s.qualifier) ++ s.id.toVector.flatMap(treeIds)
    case m: sdb.MacroExpansionTree => treeIds(m.beforeExpansion)
    case _ => Vector.empty

  private def treeExtent(t: sdb.Tree): Option[Extent] = t match
    case o: sdb.OriginalTree => o.range.map(r => (r.startLine, r.startCharacter, r.endLine, r.endCharacter))
    case a: sdb.ApplyTree => treeExtent(a.function).orElse(a.arguments.iterator.flatMap(treeExtent).nextOption())
    case a: sdb.TypeApplyTree => treeExtent(a.function)
    case _ => None

  /** Synthetic trees (implicit arguments, apply/unapply, conversions) as references, each with the definition enclosing its position. */
  private lazy val synthetics: Vector[Syn] =
    perDoc.flatMap { (doc, ss) =>
      val path = pathOf(doc.uri)
      doc.synthetics.toVector.flatMap { s =>
        s.range.toVector.flatMap { r =>
          val (line, col) = (r.startLine + 1, r.startCharacter)
          val exact = ss.find(x => x.line == line && x.col == col && x.encl.nonEmpty).map(_.encl)
          val before = ss.lastIndexWhere(x => x.line < line || (x.line == line && x.col <= col))
          val encl = exact.orElse(if before >= 0 then Some(ss(before).encl) else None).filter(_.nonEmpty)
          encl.toVector.flatMap(e => treeIds(s.tree).distinct.filter(ix.isGlobal).map(id => Syn(path, line, col, id, e, treeExtent(s.tree))))
        }
      }
    }

  /** enclosing definition -> definitions or types it references, in source or through a synthetic (one edge per pair, first site);
    * override edges link a method to its overriders. */
  private lazy val edgesFrom: Map[String, Vector[Edge]] =
    def usable(sym: String): Boolean = ix.isGlobal(sym) && ix.info(sym).exists(i => frameKinds(i.kind))
    val calls = sites.filter(s => !s.isDef && !s.imp && s.encl.nonEmpty && s.encl != s.sym && usable(s.sym))
      .map(s => s.encl -> Edge(s.sym, s.path, s.line, false))
    val implicits = synthetics.filter(s => s.encl != s.sym && usable(s.sym)).map(s => s.encl -> Edge(s.sym, s.path, s.line, false))
    val direct = (calls ++ implicits).groupMap(_._1)(_._2).view.mapValues(_.distinctBy(_.to)).toMap
    val overrides = ix.symbols.valuesIterator.filter(i => i.overriddenSymbols.nonEmpty && ix.isGlobal(i.symbol)).flatMap { i =>
      defAt(i.symbol).map(a => i.overriddenSymbols.toVector.map(p => p -> Edge(i.symbol, a.path, a.line, true)))
    }.toVector.flatten.groupMap(_._1)(_._2)
    (direct.keySet ++ overrides.keySet).map(k => k -> (direct.getOrElse(k, Vector.empty) ++ overrides.getOrElse(k, Vector.empty))).toMap

  // data hand-off: a definition builds a case class value, another definition matches or reads it; no call connects them.
  private val ApplyOf = """^(.*)\.apply\((?:\+\d+)?\)\.$""".r
  private lazy val dataTypes: Set[String] =
    ix.symbols.valuesIterator.filter(i => ix.isGlobal(i.symbol) && i.kind == Kind.CLASS && has(i, Property.CASE) && defAt(i.symbol).isDefined).map(_.symbol).toSet
  private def typeOfMember(sym: String): String = sym.take(sym.lastIndexOf('#') + 1)

  /** (case class, construction site): Company.apply(...) from synthetics, or a constructor reference */
  private lazy val builds: Vector[(String, Site, Option[Extent])] =
    val applied = synthetics.flatMap(s => s.sym match
      case ApplyOf(owner) if dataTypes(owner + "#") => Some((owner + "#", Site(s.path, s.line, s.col, s.sym, false, s.encl, false), s.extent))
      case _ => None)
    val constructed = sites.filter(s => !s.isDef && !s.imp && s.encl.nonEmpty && s.sym.contains("<init>") && dataTypes(typeOfMember(s.sym)))
      .map(s => (typeOfMember(s.sym), s, Option.empty[Extent]))
    applied ++ constructed

  private lazy val buildsBy: Map[String, Vector[(String, String, Int)]] =
    builds.map((t, s, _) => s.encl -> (t, s.path, s.line)).groupMap(_._1)(_._2).view.mapValues(_.sortBy(b => (b._2, b._3)).distinctBy(_._1)).toMap

  /** case class -> definitions that match or read it. Strong: a pattern (companion reference outside a construction) or a member access.
    * Weak: a bare type reference (signature, ascription, type argument), which only shows that the type is mentioned. */
  private lazy val (readsStrong: Map[String, Vector[Site]], readsWeak: Map[String, Vector[Site]]) =
    val extents = builds.collect { case (t, s, Some(x)) => (s.path, t) -> x }.groupMap(_._1)(_._2)
    def inside(s: Site, t: String): Boolean =
      extents.getOrElse((s.path, t), Vector.empty).exists { (sl, sc, el, ec) =>
        val (l, c) = (s.line - 1, s.col)
        (l > sl || (l == sl && c >= sc)) && (l < el || (l == el && c < ec))
      }
    val uses = sites.filter(s => !s.isDef && !s.imp && s.encl.nonEmpty && ix.isGlobal(s.sym) && !s.sym.contains("<init>")).flatMap { s =>
      if s.sym.endsWith("#") then Some(s.sym).filter(dataTypes).map(t => (t, s, false))
      else if s.sym.contains('#') then Some(typeOfMember(s.sym)).filter(dataTypes).map(t => (t, s, true))
      else if s.sym.endsWith(".") then Some(s.sym.stripSuffix(".") + "#").filter(dataTypes).filterNot(inside(s, _)).map(t => (t, s, true))
      else None
    }
    def grouped(strong: Boolean) = uses.filter(_._3 == strong).map((t, s, _) => t -> s).groupMap(_._1)(_._2)
    (grouped(true), grouped(false))

  /** edges to the definitions that match or read what src builds; weak = also those that only mention the type */
  private def dataFrom(src: String, weak: Boolean, cap: Int): Vector[Edge] =
    buildsBy.getOrElse(src, Vector.empty).flatMap { (t, p, l) =>
      val readers = readsStrong.getOrElse(t, Vector.empty) ++ (if weak then readsWeak.getOrElse(t, Vector.empty) else Vector.empty)
      // a type read in many definitions (Span, Id) says nothing about where a value goes: only narrow message-like types connect
      if readers.map(_.encl).distinct.size > cap then Vector.empty
      else readers.filter(_.encl != src).groupBy(_.encl).toVector.sortBy(_._1).map { (encl, ss) =>
        Edge(encl, p, l, false, shortName(t), ss.head.path, ss.map(_.line).distinct.sorted)
      }
    }.distinctBy(e => (e.to, e.via))

  private def allFrom(src: String, weak: Boolean = true, cap: Int = Int.MaxValue): Vector[Edge] = edgesFrom.getOrElse(src, Vector.empty) ++ dataFrom(src, weak, cap)

  private lazy val callersInto: Map[String, Vector[(String, Edge)]] =
    (edgesFrom.keySet ++ buildsBy.keySet).toVector.flatMap(k => allFrom(k).map(e => e.to -> (k, e))).groupMap(_._1)(_._2)

  /** Breadth-first over all shortest chains. Among them the one with the fewest data hand-offs wins, then the one whose hand-offs are read
    * closest to where the next hop continues (the matching branch sits next to the call it leads to). */
  private def reach(starts: Set[String], goals: Set[String], maxDepth: Int, adj: String => Vector[Edge]): Either[Int, Vector[(String, Edge)]] =
    def pick(hit: Set[String], parents: Map[String, Vector[(String, Edge)]]): Vector[(String, Edge)] =
      def paths(node: String): Iterator[Vector[(String, Edge)]] =
        if starts(node) then Iterator.single(Vector.empty)
        else parents.getOrElse(node, Vector.empty).iterator.flatMap((src, e) => paths(src).map(_ :+ (src, e)))
      def score(p: Vector[(String, Edge)]): (Int, Int) =
        val dataHops = p.count(_._2.via.nonEmpty)
        val distance = p.zip(p.drop(1)).collect { case ((_, e), (_, next)) if e.via.nonEmpty && e.readPath == next.path && e.readLines.nonEmpty =>
          e.readLines.map(r => math.abs(r - next.line)).min
        }.sum
        (dataHops, distance)
      hit.toVector.sorted.iterator.flatMap(paths).take(2000).toVector.minBy(score)
    @annotation.tailrec
    def go(frontier: Vector[String], parents: Map[String, Vector[(String, Edge)]], seen: Set[String], d: Int): Either[Int, Vector[(String, Edge)]] =
      if frontier.isEmpty || d >= maxDepth then Left(seen.size)
      else
        val level = frontier.flatMap(src => adj(src).filterNot(e => seen(e.to)).map(e => (src, e)))
        val found = level.groupMap(_._2.to)(identity)
        val hit = found.keySet.filter(goals)
        if hit.nonEmpty then Right(pick(hit, parents ++ found))
        else go(level.map(_._2.to).distinct, parents ++ found, seen ++ found.keySet, d + 1)
    go(starts.toVector, Map.empty, starts, 0)

  /** node -> (hops from the roots, the neighbour toward the roots and the edge used), up to depth hops */
  private def spread(roots: Set[String], depth: Int, next: String => Vector[(String, (String, Edge))]): Map[String, (Int, Option[(String, Edge)])] =
    @annotation.tailrec
    def go(frontier: Vector[String], seen: Map[String, (Int, Option[(String, Edge)])], d: Int): Map[String, (Int, Option[(String, Edge)])] =
      if frontier.isEmpty || d >= depth then seen
      else
        val found = frontier.flatMap(next).filterNot((m, _) => seen.contains(m)).distinctBy(_._1)
        go(found.map(_._1), seen ++ found.map((m, p) => m -> (d + 1, Some(p))), d + 1)
    go(roots.toVector, roots.map(_ -> (0, Option.empty[(String, Edge)])).toMap, 0)

  private def step(src: String, e: Edge): Step = Step(At(e.path, e.line), shortName(src), shortName(e.to), e.dispatch, e.via)

  /** Shortest static call chain from one definition (or every member of a type) to another: one step per hop, with the call site and the
    * enclosing definition. Edges: references (calls, method values, function arguments, implicit arguments from synthetics), then
    * override dispatch (a call to a trait or abstract member continues at its implementations), then data hand-off (a definition builds
    * a case class, another matches it or reads its members; last, one that only mentions its type). Each wider edge kind is tried only when the narrower ones do not connect the two. When
    * nothing connects them, the nearest partial chains from the start and back from the target are printed with the missing link named. */
  def callPath(from: String, to: String, maxDepth: Int = 8, tests: Boolean = false, show: Int = 30): Qr[Step] =
    (resolve(from), resolve(to)) match
      case (Res.Failed(m), _) => empty(m)
      case (_, Res.Failed(m)) => empty(m)
      case (Res.Found(fs, fl), Res.Found(ts, tl)) =>
        val starts = (fs ++ fs.flatMap(membersDeep(_))).toSet
        val goals = (ts ++ ts.flatMap(membersDeep(_))).toSet -- starts
        val allowTests: Edge => Boolean = e => tests || !QueryPaths.isTestPath(e.path)
        val refsOnly: String => Vector[Edge] = s => edgesFrom.getOrElse(s, Vector.empty).filter(e => !e.dispatch && allowTests(e))
        val withDispatch: String => Vector[Edge] = s => edgesFrom.getOrElse(s, Vector.empty).filter(allowTests)
        def data(weak: Boolean, cap: Int): String => Vector[Edge] = s => allFrom(s, weak, cap).filter(allowTests)
        val withTypeUse = data(weak = true, Int.MaxValue)
        // wider data edges only when the narrower ones do not connect: few readers first, then more; a mere type mention last
        val tiers = Vector(refsOnly, withDispatch, data(false, 4), data(false, 12), data(true, 12), withTypeUse)
        tiers.foldLeft(Left(0): Either[Int, Vector[(String, Edge)]])((acc, adj) => acc.orElse(reach(starts, goals, maxDepth, adj))) match
          case Right(path) =>
            val steps = path.map(step)
            new Qr(steps, s"$fl -> $tl (${steps.size} hops)", "", show, n => s"callPath(${lit(from)}, ${lit(to)}, show = $n)")
          case Left(n) =>
            empty(s"no static call path $fl -> $tl within $maxDepth hops ($n definitions reached" + (if tests then "" else "; tests = true includes test code") + ")\n" +
              partialChains(fl, tl, starts, goals, withTypeUse, allowTests))

  /** Meet in the middle: what the start reaches within 3 hops and what reaches the target within 3 hops, joined at the closest pair. */
  private def partialChains(fl: String, tl: String, starts: Set[String], goals: Set[String], adj: String => Vector[Edge], allowTests: Edge => Boolean): String =
    val limit = 3
    val fw = spread(starts, limit, s => adj(s).map(e => e.to -> (s, e)))
    val bw = spread(goals, limit, n => callersInto.getOrElse(n, Vector.empty).filter(p => allowTests(p._2)).map((src, e) => src -> (n, e)))
    def common(a: String, b: String): Int = a.split('/').zip(b.split('/')).takeWhile(_ == _).length
    // members (methods, vals) rather than the types around them; nearest first
    def candidates(m: Map[String, (Int, Option[(String, Edge)])]) =
      val all = m.toVector.flatMap((s, v) => defAt(s).map(a => (s, v._1, a)))
      val members = all.filter(c => ix.info(c._1).exists(i => !typeKinds(i.kind)))
      (if members.nonEmpty then members else all).sortBy(c => (c._2, c._1)).take(300)
    val fc = candidates(fw)
    val bc = candidates(bw)
    // closeness in the source tree decides: shared directories, the same file, then nearby lines; reaching further on both sides only breaks ties
    val pairs = for f <- fc; g <- bc yield
      val same = if f._3.path == g._3.path then 5 - math.min(math.abs(f._3.line - g._3.line), 50) / 10.0 else 0.0
      ((common(f._3.path, g._3.path) * 10) + same + (f._2 + g._2) / 10.0, f, g)
    val best = pairs.sortBy(p => (-p._1, p._2._1, p._3._1)).headOption
    def forwardChain(node: String): Vector[Step] =
      @annotation.tailrec
      def go(n: String, acc: Vector[Step]): Vector[Step] = fw.get(n).flatMap(_._2) match
        case Some((p, e)) => go(p, step(p, e) +: acc)
        case None => acc
      go(node, Vector.empty)
    def backwardChain(node: String): Vector[Step] =
      @annotation.tailrec
      def go(n: String, acc: Vector[Step]): Vector[Step] = bw.get(n).flatMap(_._2) match
        case Some((p, e)) => go(p, acc :+ step(n, e))
        case None => acc
      go(node, Vector.empty)
    def names(m: Map[String, (Int, Option[(String, Edge)])], roots: Set[String], skip: Set[String]): String =
      val ns = m.keySet.filterNot(s => roots(s) || skip(s)).toVector.map(shortName).distinct.sorted
      if ns.isEmpty then "none" else ns.take(6).mkString(", ") + (if ns.size > 6 then s" +${ns.size - 6} more" else "")
    best match
      case None => s"nothing reached from $fl and nothing calls $tl: no edge to follow either way"
      case Some((_, f, g)) =>
        val fchain = forwardChain(f._1)
        val bchain = backwardChain(g._1)
        val head = s"nearest partial chains (up to $limit hops each side):"
        val fromPart = if fchain.isEmpty then Vector(s"  from $fl: ends at the start itself") else s"  from $fl:" +: fchain.map(s => s"    $s")
        val toPart = if bchain.isEmpty then Vector(s"  to $tl: starts at the target itself") else s"  to $tl:" +: bchain.map(s => s"    $s")
        val gap = s"  missing edge: ${shortName(f._1)} -> ${shortName(g._1)} (no reference, override, implicit argument or data hand-off in SemanticDB; reflection, a registry or generated code would hide one)"
        val also = s"  also reached from $fl: ${names(fw, starts, Set(f._1))}; also reaching $tl: ${names(bw, goals, Set(g._1))}"
        (head +: (fromPart ++ Vector(gap) ++ toPart :+ also)).mkString("\n")
