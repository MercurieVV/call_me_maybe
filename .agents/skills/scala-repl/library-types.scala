import tastyquery.Contexts.Context
import tastyquery.Modifiers.Visibility
import tastyquery.Symbols.*
import tastyquery.Types.*
import tastyquery.jdk.ClasspathLoaders
import java.lang.reflect as jr
import scala.util.Try

/** Library types (not in the SemanticDB index) described with the same output contract as TypeDescription: one member
  * per line, compact Scala-ish signatures, declared first, then inherited, paginated by TypeDescription.paginate.
  *
  * Source order: TASTy from the REPL classpath (tasty-query; it also reads Scala 2 pickles and Java classfiles), then Java
  * reflection for classes the TASTy classpath does not hold (JDK modules other than java.base, REPL-defined classes,
  * anonymous classes). The TASTy classpath is built on the first library lookup, never at startup.
  *
  * Static view of a value (describe(value)): the runtime class is replaced by the first public, non-internal type above it:
  * anonymous, synthetic, hidden (lambda), scope-private (Vector1, Map3) and JDK-internal (sun.*, jdk.internal.*, non-public)
  * classes are skipped, superclass before interfaces. Module classes (Nil$, os.read$) are described as the object itself.
  */
object LibraryTypes:
  import TypeDescription.Member

  /** Short names tried in this order after the name itself. The first prefix with a hit wins; the header shows the full name. */
  val Prefixes: Vector[String] = Vector(
    "", "scala.", "scala.collection.immutable.", "scala.collection.", "scala.util.", "java.lang.", "os.",
    "scala.concurrent.", "scala.meta.internal.semanticdb.", "scala.meta.", "java.nio.file.", "java.util.", "java.io.", "java.time.")

  val noiseClasses: Set[String] = Set(
    "java.lang.Object", "scala.Any", "scala.AnyRef", "scala.AnyVal", "scala.Matchable", "scala.Product", "scala.Serializable",
    "java.io.Serializable", "scala.Equals", "java.lang.Cloneable", "java.util.RandomAccess")
  private val boilerplate: Set[String] = Set(
    "toString", "hashCode", "equals", "canEqual", "productArity", "productElement", "productElementName",
    "productElementNames", "productIterator", "productPrefix", "writeReplace", "clone", "finalize", "getClass",
    "notify", "notifyAll", "wait", "isInstanceOf", "asInstanceOf", "eq", "ne", "synchronized", "##", "==", "!=")
  /** Tuple2 inherits dozens of match-type methods from Tuple and *:; they bury _1 and _2. */
  private val tupleNoise: Set[String] = Set("scala.Tuple", "scala.*:")
  private val usefulSynthetic: Set[String] = Set("copy", "apply", "unapply", "fromProduct", "values", "valueOf", "ordinal")

  // ---- parsing type text ------------------------------------------------------------------------------------------

  final case class Ty(head: String, args: Vector[String])

  private def splitTop(s: String, sep: Char): Vector[String] =
    val (parts, last, _) = s.foldLeft((Vector.empty[String], new StringBuilder, 0)) { case ((acc, cur, depth), c) =>
      if (c == '[' || c == '(') then (acc, cur.append(c), depth + 1)
      else if (c == ']' || c == ')') then (acc, cur.append(c), depth - 1)
      else if (c == sep && depth == 0) then (acc :+ cur.toString.trim, new StringBuilder, depth)
      else (acc, cur.append(c), depth)
    }
    (parts :+ last.toString.trim).filter(_.nonEmpty)

  private def closesAtEnd(s: String): Boolean =
    s.startsWith("(") && s.endsWith(")") && {
      val depths = s.scanLeft(0)((d, c) => if c == '(' || c == '[' then d + 1 else if c == ')' || c == ']' then d - 1 else d)
      depths.slice(1, depths.size - 1).forall(_ > 0)
    }

  private val Kinds = """^(?:object|class|trait|enum|package|case class)\s+""".r
  private val Plain = """[A-Za-z_][\w.$]*""".r

  /** A type as the compiler prints it: Vector[scala.meta.X], (String, Int), os.Path, A => B. None for unions, intersections and the like. */
  def parseType(raw: String): Option[Ty] =
    val s = Kinds.replaceFirstIn(raw.trim, "").stripSuffix(".type").trim
    if s.isEmpty then None
    else if closesAtEnd(s) then
      val inner = s.substring(1, s.length - 1)
      splitTop(inner, ',') match
        case parts if parts.size >= 2 => Some(Ty(s"scala.Tuple${parts.size}", parts))
        case _ => parseType(inner)
    else if splitTop(s, '|').size > 1 || splitTop(s, '&').size > 1 then None
    else s.indexOf("=>") match
      case i if i > 0 && s.take(i).count(c => c == '[' || c == '(') == s.take(i).count(c => c == ']' || c == ')') =>
        val lhs = s.take(i).trim
        val params = if closesAtEnd(lhs) then splitTop(lhs.substring(1, lhs.length - 1), ',') else Vector(lhs)
        Some(Ty(s"scala.Function${params.size}", params :+ s.drop(i + 2).trim))
      case _ =>
        val open = s.indexOf('[')
        if open > 0 && s.endsWith("]") then
          Some(Ty(s.take(open).trim, splitTop(s.substring(open + 1, s.length - 1), ','))).filter(t => Plain.matches(t.head))
        else Some(Ty(s, Vector.empty)).filter(t => Plain.matches(t.head))

  private val Qualifier = """\b(?:[a-z_][a-z0-9_]*\.)+(?=[A-Z])""".r
  /** scala.meta.internal.semanticdb.TextDocument -> TextDocument, for display only. */
  def shorten(s: String): String = Qualifier.replaceAllIn(s, "")

  // ---- the TASTy classpath, built lazily --------------------------------------------------------------------------

  private def loaderUrls(l: ClassLoader): Vector[String] = Option(l) match
    case None => Vector.empty
    case Some(loader) =>
      val own = loader match
        case u: java.net.URLClassLoader => u.getURLs.toVector.flatMap(url => Try(java.nio.file.Paths.get(url.toURI).toString).toOption)
        case _ => Vector.empty
      own ++ loaderUrls(loader.getParent)

  def classpathFiles(): List[java.nio.file.Path] =
    val sep = java.io.File.pathSeparator
    val fromProps = sys.props.getOrElse("java.class.path", "").split(sep).toVector
    val extra = (sys.env.get("SCALA_REPL_EXTRA_CLASSPATH") ++ sys.props.get("scala.repl.extra.classpath")).toVector.flatMap(_.split(sep))
    val loaders = loaderUrls(getClass.getClassLoader) ++ loaderUrls(Thread.currentThread.getContextClassLoader)
    val codeSources = Vector[Class[?]](classOf[scala.Option[?]], getClass).flatMap(c =>
      Option(c.getProtectionDomain).flatMap(d => Option(d.getCodeSource)).flatMap(s => Try(java.nio.file.Paths.get(s.getLocation.toURI).toString).toOption))
    (fromProps ++ extra ++ loaders ++ codeSources).filter(_.nonEmpty).distinct
      .map(java.nio.file.Paths.get(_)).filter(java.nio.file.Files.exists(_)).toList

  /** java.base only: loading every JDK module costs about 0.6 s more; other JDK classes use reflection. */
  private def jdkBase: List[java.nio.file.Path] =
    Try(java.nio.file.FileSystems.getFileSystem(java.net.URI.create("jrt:/")).getPath("modules", "java.base")).toOption.toList

  lazy val tastyEntries: Either[String, List[tastyquery.Classpaths.ClasspathEntry]] =
    val files = classpathFiles() ++ jdkBase
    Try(ClasspathLoaders.read(files)).toEither.left.map(e => String.valueOf(e.getMessage)).orElse {
      // one unreadable entry (a project root on the classpath, a stray .tasty) must not disable the whole lookup: read entry by entry
      val readable = files.flatMap(p => Try(ClasspathLoaders.read(List(p))).toOption.toList.flatten)
      if readable.isEmpty then Left("no classpath entry could be read by tasty-query") else Right(readable)
    }

  /** Number of trailing classpath entries that are the JDK (not scanned for extensions). */
  def jdkEntryCount: Int = jdkBase.size

  lazy val tasty: Either[String, Context] =
    tastyEntries.flatMap(es => Try(Context.initialize(es)).toEither.left.map(e => String.valueOf(e.getMessage)))

  def withCtx[A](f: Context ?=> A): Option[A] = tasty.toOption.flatMap(c => Try(f(using c)).toOption)

  /** Milliseconds to build the TASTy classpath (forces it); for the latency report. */
  def warmUp(): Long =
    val t0 = System.nanoTime
    tasty.fold(_ => (), _ => ())
    (System.nanoTime - t0) / 1000000

  def tastyError: Option[String] = tasty.left.toOption

  // ---- printing TASTy types ---------------------------------------------------------------------------------------

  /** subst: class type parameters by name; lambda: parameters of a type lambda being applied. */
  final case class Env(subst: Map[String, String], lambda: Map[String, String] = Map.empty)
  private val FunctionN = """(?:Impure)?Function(\d+)""".r
  private val ContextFunctionN = """(?:Impure)?ContextFunction(\d+)""".r
  private val TupleN = """Tuple(\d+)""".r

  private def arrow(params: Vector[String], result: String, op: String): String =
    params match
      case Vector(p) if !p.contains("=>") => s"$p $op $result"
      case Vector(p) => s"($p) $op $result"
      case ps => s"(${ps.mkString(", ")}) $op $result"

  /** Function types and tuples print as sugar; anything else as Name[args]. */
  private def applied(head: String, args: Vector[String]): String = head match
    case FunctionN(n) if args.size == n.toInt + 1 => arrow(args.init, args.last, "=>")
    case ContextFunctionN(n) if args.size == n.toInt + 1 => arrow(args.init, args.last, "?=>")
    case TupleN(n) if args.size == n.toInt && args.size >= 2 => args.mkString("(", ", ", ")")
    case "&" if args.size == 2 => s"${args(0)} & ${args(1)}"
    case "|" if args.size == 2 => s"${args(0)} | ${args(1)}"
    case _ if args.isEmpty => head
    case _ => s"$head[${args.mkString(", ")}]"

  def cleanName(n: String): String =
    if n == "<FromJavaObject>" then "Object"
    else if n.endsWith("$") && n.length > 1 then n.dropRight(1) + ".type"
    else n

  def boundsText(b: TypeBounds, env: Env)(using Context): String =
    val low = showType(b.low, env)
    val high = showType(b.high, env)
    (if low == "Nothing" then "" else s" >: $low") + (if high == "Any" || high == "Object" || high == "AnyKind" then "" else s" <: $high")

  private def showArg(t: TypeOrWildcard, env: Env)(using Context): String = t match
    case w: WildcardTypeArg =>
      val b = boundsText(w.bounds, env)
      if b.isEmpty then "?" else "?" + b
    case ty: Type => showType(ty, env)

  def showType(t: Type, env: Env)(using Context): String = t match
    case tr: TypeRef =>
      val n = tr.name.toString
      tr.prefix match
        case _: ThisType if env.subst.contains(n) => env.subst(n)
        case _ => cleanName(n)
    case at: AppliedType =>
      val args = at.args.toVector.map(showArg(_, env))
      at.tycon match
        case tr: TypeRef => applied(tr.name.toString, args)
        case l: TypeLambda if l.paramNames.size == args.size => showType(l.resultType, env.copy(lambda = env.lambda ++ l.paramNames.map(_.toString).zip(args)))
        case other => s"${showType(other, env)}[${args.mkString(", ")}]"
    case p: TypeParamRef => env.lambda.getOrElse(p.paramName.toString, p.paramName.toString)
    case p: TermParamRef => p.paramName.toString + ".type"
    case tr: TermRef => tr.name.toString + ".type"
    case _: ThisType => "this.type"
    case b: ByNameType => "=> " + showType(b.resultType, env)
    case r: RepeatedType => showType(r.elemType, env) + "*"
    case a: AnnotatedType => showType(a.typ, env)
    case a: AndType => s"${showType(a.first, env)} & ${showType(a.second, env)}"
    case o: OrType => s"${showType(o.first, env)} | ${showType(o.second, env)}"
    case l: TypeLambda => s"[${l.paramNames.map(_.toString).mkString(", ")}] =>> ${showType(l.resultType, env)}"
    case c: ConstantType => c.value.value match
      case s: String => "\"" + s + "\""
      case other => String.valueOf(other)
    case r: TypeRefinement => showType(r.parent, env) + " {...}"
    case r: TermRefinement => showType(r.parent, env) + " {...}"
    case r: RecType => showType(r.parent, env)
    case _: MatchType => "<match type>"
    case p: TypeProxy => showType(p.underlying, env)
    case other => other.toString.take(40)

  val SyntheticParam = """(?:x\$\d+|arg\d+|\$\d+|evidence\$\d+)""".r

  /** (tail after the member name, final result type). */
  def sigOf(tpe: TypeOrMethodic, env: Env)(using Context): (String, String) = tpe match
    case p: PolyType =>
      val tps = p.paramNames.zip(p.paramTypeBounds).map((n, b) => n.toString + boundsText(b, env)).mkString(", ")
      val (tail, ret) = sigOf(p.resultType, env)
      (s"[$tps]$tail", ret)
    case m: MethodType =>
      val named = m.paramNames.map(_.toString).zip(m.paramTypes)
      val ps = named.map { (n, ty) =>
        val shown = showType(ty, env)
        if SyntheticParam.matches(n) then shown else s"$n: $shown"
      }.mkString(", ")
      val mod = if m.isContextual then "using " else if m.isImplicit then "implicit " else ""
      val (tail, ret) = sigOf(m.resultType, env)
      (s"($mod$ps)$tail", ret)
    case ty: Type =>
      val s = showType(ty, env)
      (": " + s, s)

  /** Parameter clauses only, for constructors. */
  private def ctorTail(tpe: TypeOrMethodic, env: Env)(using Context): String = tpe match
    case p: PolyType =>
      // a constructor's type parameters are the class's: show the type arguments when the caller gave them
      val bound = p.paramNames.map(_.toString).flatMap(n => env.subst.get(n).map(n -> _))
      ctorTail(p.resultType, env.copy(lambda = env.lambda ++ bound))
    case m: MethodType =>
      val named = m.paramNames.map(_.toString).zip(m.paramTypes)
      val ps = named.map((n, ty) => if SyntheticParam.matches(n) then showType(ty, env) else s"$n: ${showType(ty, env)}").mkString(", ")
      s"($ps)" + ctorTail(m.resultType, env)
    case _ => ""

  // ---- members from TASTy -----------------------------------------------------------------------------------------

  def isPublic(s: TermOrTypeSymbol): Boolean = s.visibility == Visibility.Public

  def termMember(t: TermSymbol, owner: ClassSymbol, env: Env, origin: Option[String], tupleLike: Boolean)(using Context): Option[Member] =
    val n = t.name.toString
    val tupleField = tupleLike && n.matches("_\\d+")
    val hidden = !isPublic(t) || (n.contains('$') && n != "<init>") || (boilerplate(n) && !tupleField) || (n.matches("_\\d+") && !tupleField) ||
      (t.isSynthetic && !usefulSynthetic(n) && !tupleField && n != "<init>") || t.isSetter || t.isModuleVal
    if hidden then None
    else
      val tpe = Try(t.typeAsSeenFrom(owner.thisType)).getOrElse(t.declaredType)
      if n == "<init>" then
        if owner.isTrait || owner.isAbstractClass || owner.isModuleClass then None
        else Some(ctorTail(tpe, env)).filter(tail => tail != "()" && tail.nonEmpty).map(tail => Member("new", "new", tail, "", origin))
      else
        val (tail, ret) = sigOf(tpe, env)
        val word =
          if t.isGivenOrUsing then "given"
          else t.kind.toString match
            case "Val" => "val"
            case "LazyVal" => "lazy val"
            case "Var" => "var"
            case _ => "def"
        Some(Member(word, n, tail, ret, origin))

  private def typeMember(s: TypeSymbol, env: Env, origin: Option[String])(using Context): Option[Member] =
    val n = s.name.toString
    if !isPublic(s) || (n.contains('$') && !(s.isClass && s.asClass.isModuleClass)) || s.isSynthetic then None
    else s match
      case c: ClassSymbol =>
        val word = if c.isModuleClass then "object" else if c.isTrait then "trait" else "class"
        Some(Member(word, n.stripSuffix("$"), "", "", origin))
      case tm: TypeMemberSymbol =>
        val tail = tm.typeDef match
          case a: TypeMemberDefinition.TypeAlias => " = " + showType(a.alias, env)
          case _ => boundsText(tm.declaredBounds, env)
        Some(Member("type", n, tail, "", origin))
      case _ => None

  def declaredOf(cls: ClassSymbol, owner: ClassSymbol, env: Env, origin: Option[String], tupleLike: Boolean)(using Context): Vector[Member] =
    cls.declarations.toVector.flatMap {
      case t: TermSymbol => Try(termMember(t, owner, env, origin, tupleLike)).toOption.flatten
      case s: TypeSymbol => Try(typeMember(s, env, origin)).toOption.flatten
    }.pipe(ordered)

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)

  private def rank(word: String): Int = word match
    case "new" => 0
    case "val" | "var" | "lazy val" | "given" => 1
    case "def" => 2
    case _ => 3

  /** TASTy lists declarations in no useful order: constructors, then values, then methods, then types; by name inside each. */
  private def ordered(ms: Vector[Member]): Vector[Member] = ms.sortBy(m => (rank(m.word), m.name, m.tail))

  def keyOf(m: Member): String = s"${m.name}${m.tail.stripSuffix(m.ret)}"

  /** Members of the parents in linearization order, minus Any/Object-level noise, minus anything already seen. */
  def inheritedOf(cls: ClassSymbol, env: Env, tupleLike: Boolean, seen: Set[String])(using Context): Vector[Member] =
    cls.linearization.drop(1).filterNot(p => noiseClasses(p.displayFullName) || (tupleLike && tupleNoise(p.displayFullName))).foldLeft((Vector.empty[Member], seen)) { case ((acc, known), p) =>
      val fresh = declaredOf(p, cls, env, Some(p.name.toString.stripSuffix("$")), tupleLike).filter(m => m.word != "new" && !known(keyOf(m))).distinctBy(keyOf)
      (acc ++ fresh, known ++ fresh.map(keyOf))
    }._1

  // ---- members from Java reflection -------------------------------------------------------------------------------

  private def simpleName(c: Class[?]): String =
    val raw = c.getName
    val base = raw.substring(raw.lastIndexOf('.') + 1)
    val last = base.split('$').filter(_.nonEmpty).lastOption.getOrElse(base)
    scala.reflect.NameTransformer.decode(if last.forall(_.isDigit) then base else last)

  private def reflectType(t: jr.Type, env: Env): String = t match
    case c: Class[?] =>
      if c.isArray then s"Array[${reflectType(c.getComponentType, env)}]"
      else c match
        case _ if c == java.lang.Void.TYPE => "Unit"
        case _ if c == java.lang.Integer.TYPE => "Int"
        case _ if c == java.lang.Long.TYPE => "Long"
        case _ if c == java.lang.Boolean.TYPE => "Boolean"
        case _ if c == java.lang.Double.TYPE => "Double"
        case _ if c == java.lang.Float.TYPE => "Float"
        case _ if c == java.lang.Short.TYPE => "Short"
        case _ if c == java.lang.Byte.TYPE => "Byte"
        case _ if c == java.lang.Character.TYPE => "Char"
        case _ => simpleName(c)
    case p: jr.ParameterizedType => applied(reflectType(p.getRawType, env), p.getActualTypeArguments.toVector.map(reflectType(_, env)))
    case v: jr.TypeVariable[?] => env.subst.getOrElse(v.getName, v.getName)
    case w: jr.WildcardType =>
      val up = w.getUpperBounds.toVector.filterNot(_ == classOf[Object])
      val low = w.getLowerBounds.toVector
      if low.nonEmpty then s"? >: ${reflectType(low.head, env)}" else if up.nonEmpty then s"? <: ${reflectType(up.head, env)}" else "?"
    case g: jr.GenericArrayType => s"Array[${reflectType(g.getGenericComponentType, env)}]"
    case other => other.getTypeName

  private def isScalaClass(c: Class[?]): Boolean =
    c.getName.startsWith("scala.") || classOf[scala.Product].isAssignableFrom(c) || c.getAnnotations.exists(a => a.annotationType.getName.startsWith("scala."))

  private def reflectMethod(m: jr.Method, scalaStyle: Boolean, env: Env, origin: Option[String]): Option[Member] =
    val name = scala.reflect.NameTransformer.decode(m.getName)
    if m.isSynthetic || m.isBridge || name.contains('$') || boilerplate(name) || (name.matches("_\\d+") && !scalaStyle) then None
    else
      val tps = m.getTypeParameters.toVector.map { tv =>
        val bounds = tv.getBounds.toVector.filterNot(_ == classOf[Object]).map(reflectType(_, env))
        tv.getName + (if bounds.isEmpty then "" else " <: " + bounds.mkString(" & "))
      }
      val ps = m.getParameters.toVector
      val params = ps.zip(m.getGenericParameterTypes).map { (p, gt) =>
        val shown = if m.isVarArgs && (p eq ps.last) then reflectType(gt, env).replaceFirst("^Array\\[(.*)\\]$", "$1*") else reflectType(gt, env)
        if p.isNamePresent && !SyntheticParam.matches(p.getName) then s"${p.getName}: $shown" else shown
      }
      val ret = reflectType(m.getGenericReturnType, env)
      val tparams = if tps.isEmpty then "" else tps.mkString("[", ", ", "]")
      val clause = if params.isEmpty && scalaStyle && ret != "Unit" && tparams.isEmpty then "" else s"(${params.mkString(", ")})"
      Some(Member("def", name, s"$tparams$clause: $ret", ret, origin))

  private def reflectField(f: jr.Field, env: Env, origin: Option[String]): Option[Member] =
    if f.isSynthetic || f.getName.contains('$') then None
    else
      val shown = reflectType(f.getGenericType, env)
      Some(Member(if jr.Modifier.isFinal(f.getModifiers) then "val" else "var", f.getName, ": " + shown, shown, origin))

  private def reflectDeclared(c: Class[?], statics: Boolean, env: Env, origin: Option[String]): Vector[Member] =
    val scalaStyle = isScalaClass(c)
    def keep(mods: Int) = jr.Modifier.isPublic(mods) && jr.Modifier.isStatic(mods) == statics
    val methods = Try(c.getDeclaredMethods.toVector).getOrElse(Vector.empty).filter(m => keep(m.getModifiers)).sortBy(m => (m.getName, m.getParameterCount))
    val fields = Try(c.getDeclaredFields.toVector).getOrElse(Vector.empty).filter(f => keep(f.getModifiers))
    val ctors =
      if statics || c.isInterface || jr.Modifier.isAbstract(c.getModifiers) then Vector.empty
      else Try(c.getConstructors.toVector).getOrElse(Vector.empty).flatMap { k =>
        val ps = k.getParameters.toVector.zip(k.getGenericParameterTypes).map((p, gt) =>
          if p.isNamePresent && !SyntheticParam.matches(p.getName) then s"${p.getName}: ${reflectType(gt, env)}" else reflectType(gt, env))
        if ps.isEmpty then None else Some(Member("new", "new", ps.mkString("(", ", ", ")"), "", origin))
      }
    ctors ++ fields.flatMap(reflectField(_, env, origin)) ++ methods.flatMap(reflectMethod(_, scalaStyle, env, origin))

  private def reflectParents(c: Class[?]): Vector[Class[?]] =
    @annotation.tailrec
    def go(queue: List[Class[?]], seen: Vector[Class[?]]): Vector[Class[?]] = queue match
      case Nil => seen
      case h :: t if seen.contains(h) || noiseClasses(h.getName) => go(t, seen)
      case h :: t => go(t ++ Option(h.getSuperclass).toList ++ h.getInterfaces.toList, seen :+ h)
    go(Option(c.getSuperclass).toList ++ c.getInterfaces.toList, Vector.empty)

  // ---- locating a class -------------------------------------------------------------------------------------------

  final case class Located(fqn: String, instance: Option[ClassSymbol], module: Option[ClassSymbol], java: Option[Class[?]])

  def tastyClass(fqn: String)(using c: Context): Option[ClassSymbol] =
    Try(c.findStaticClass(fqn)).toOption.orElse(Try(c.findTopLevelClass(fqn)).toOption).orElse(aliasClass(fqn))

  def tastyModule(fqn: String)(using c: Context): Option[ClassSymbol] =
    Try(c.findStaticModuleClass(fqn)).toOption.orElse(Try(c.findTopLevelModuleClass(fqn)).toOption)

  /** scala.Vector, scala.List and similar aliases in the scala package. */
  private def aliasClass(fqn: String)(using c: Context): Option[ClassSymbol] =
    Try(c.findStaticType(fqn)).toOption.flatMap {
      case tm: TypeMemberSymbol => tm.typeDef match
        case a: TypeMemberDefinition.TypeAlias =>
          val target = a.alias match
            case tr: TypeRef => Some(tr)
            case at: AppliedType => at.tycon match
              case tr: TypeRef => Some(tr)
              case _ => None
            case _ => None
          target.flatMap(tr => tr.optSymbol.collect { case cs: ClassSymbol => cs })
        case _ => None
      case _ => None
    }

  private def javaClass(fqn: String): Option[Class[?]] =
    val loaders = Vector(getClass.getClassLoader, Thread.currentThread.getContextClassLoader).flatMap(Option(_)).distinct
    loaders.iterator.flatMap(l => Try(Class.forName(fqn, false, l)).toOption).nextOption()

  private def locate(fqn: String): Option[Located] =
    val fromTasty = withCtx {
      val inst = tastyClass(fqn)
      val mod = tastyModule(fqn)
      if inst.isDefined || mod.isDefined then Some(Located(inst.map(_.displayFullName).getOrElse(fqn), inst, mod, None)) else None
    }.flatten
    fromTasty.orElse(javaClass(fqn).map(c => Located(c.getName, None, None, Some(c))))

  def locateByName(head: String): Option[Located] =
    val candidates = (if head.contains('.') then Vector(head) else Vector.empty) ++ Prefixes.map(_ + head)
    candidates.distinct.iterator.flatMap(locate).nextOption()

  // ---- the static view of a runtime class --------------------------------------------------------------------------

  private val internalPackages = Vector("sun.", "jdk.internal.", "com.sun.", "jdk.", "scala.runtime.")

  private def scopePrivate(c: Class[?]): Boolean =
    withCtx {
      val fqn = c.getName.stripSuffix("$")
      tastyClass(fqn).orElse(tastyClass(fqn.replace('$', '.'))).exists(cs => !isPublic(cs))
    }.getOrElse(false)

  private def internal(c: Class[?]): Boolean =
    c.isAnonymousClass || c.isSynthetic || c.isHidden || c.isLocalClass ||
      !jr.Modifier.isPublic(c.getModifiers) || internalPackages.exists(c.getName.startsWith) || scopePrivate(c)

  /** The first public, non-internal class or trait at or above c; c itself when none is found. */
  def staticView(c: Class[?]): Class[?] =
    if c.isArray || c.isPrimitive || !internal(c) then c
    else
      val next = Option(c.getSuperclass).filterNot(_ == classOf[Object]).toVector ++ c.getInterfaces.toVector.filterNot(i => noiseClasses(i.getName))
      next.iterator.map(staticView).find(v => v != c && !internal(v)).getOrElse(c)

  private def locateClass(c: Class[?]): Located =
    val name = c.getName
    val plain = name.stripSuffix("$")
    // $colon$colon is ::, $plus$plus is ++: TASTy names are decoded
    val fqns = Vector(plain, scala.reflect.NameTransformer.decode(plain), plain.replace('$', '.'), scala.reflect.NameTransformer.decode(plain).replace('$', '.')).distinct
    fqns.iterator.flatMap(f => locate(f).filter(l => l.instance.isDefined || l.module.isDefined)).nextOption()
      .map(l => if name.endsWith("$") then l.copy(instance = None) else l.copy(module = None))
      .getOrElse(Located(name, None, None, Some(c)))

  // ---- assembling and rendering -----------------------------------------------------------------------------------

  private final case class Lib(title: String, declared: Vector[Member], companion: Vector[Member], inherited: Vector[Member], companionPrefix: String, tag: String)

  private val cache = scala.collection.concurrent.TrieMap.empty[(String, Vector[String]), Option[Lib]]

  private def tastyLib(l: Located, args: Vector[String]): Option[Lib] =
    withCtx {
      l.instance.map { cls =>
        val names = cls.typeParams.map(_.name.toString).toVector
        val subst = if args.size == names.size then names.zip(args.map(shorten)).toMap else Map.empty[String, String]
        val env = Env(subst)
        val tupleLike = TupleN.matches(cls.name.toString) && cls.displayFullName.startsWith("scala.")
        val declared = declaredOf(cls, cls, env, None, tupleLike).distinctBy(keyOf)
        val inherited = inheritedOf(cls, env, tupleLike, declared.map(keyOf).toSet)
        val companion = l.module.map(m => declaredOf(m, m, env, None, false).filter(_.word != "new")).getOrElse(Vector.empty)
        val shownParams = if names.isEmpty then "" else names.map(n => subst.getOrElse(n, n)).mkString("[", ", ", "]")
        Lib(l.fqn + shownParams + "#", declared, companion.distinctBy(keyOf), inherited, l.fqn.split('.').last + ".", "")
      }.orElse(l.module.map { mod =>
        val env = Env(Map.empty)
        val declared = declaredOf(mod, mod, env, None, false).filter(_.word != "new").distinctBy(keyOf)
        Lib(l.fqn + ".", declared, Vector.empty, inheritedOf(mod, env, false, declared.map(keyOf).toSet), "", "")
      })
    }.flatten

  private def reflectLib(c: Class[?], args: Vector[String]): Lib =
    val names = c.getTypeParameters.toVector.map(_.getName)
    val subst = if args.size == names.size then names.zip(args.map(shorten)).toMap else Map.empty[String, String]
    val env = Env(subst)
    val declared = reflectDeclared(c, statics = false, env, None).distinctBy(keyOf)
    val statics = reflectDeclared(c, statics = true, env, None).distinctBy(keyOf)
    val inherited = reflectParents(c).foldLeft((Vector.empty[Member], declared.map(keyOf).toSet)) { case ((acc, known), p) =>
      val fresh = reflectDeclared(p, statics = false, env, Some(simpleName(p))).filter(m => m.word != "new" && !known(keyOf(m))).distinctBy(keyOf)
      (acc ++ fresh, known ++ fresh.map(keyOf))
    }._1
    val shown = if names.isEmpty then "" else names.map(n => subst.getOrElse(n, n)).mkString("[", ", ", "]")
    // REPL-defined classes are named rs$line$1$Doc; show Doc
    val title = if c.getName.contains("$line$") then simpleName(c) else c.getName
    Lib(title + shown + "#", declared, statics, inherited, simpleName(c) + ".", " [reflection]")

  private def libFor(l: Located, args: Vector[String]): Option[Lib] =
    cache.getOrElseUpdate((s"${l.fqn}/${l.instance.isDefined}/${l.module.isDefined}", args),
      tastyLib(l, args).orElse(l.java.orElse(javaClass(l.fqn)).map(reflectLib(_, args))))

  private def linesOf(lib: Lib, filter: String, inherited: Boolean, ext: Vector[Extensions.Line]): (String, Vector[String]) =
    val keep = TypeDescription.matcher(filter)
    // declared-only views (inherited = false) leave out the extension section too
    val extLines = if inherited then ext.filter(l => keep(l.member)) else Vector.empty
    val decl = lib.declared.filter(keep).map(_.text(""))
    val comp = lib.companion.filter(keep).map(_.text(lib.companionPrefix))
    val inh = if inherited then lib.inherited.filter(keep).map(m => m.text("") + m.origin.fold("")(o => s"  // $o")) else Vector.empty
    val counts = (if inherited then s"${decl.size} declared, ${inh.size} inherited" else s"${decl.size} declared") +
      (if comp.isEmpty then "" else s", ${comp.size} static/companion") + (if extLines.isEmpty then "" else s", ${extLines.size} ext")
    val filterNote = if filter.isEmpty then "" else s" filter=$filter"
    (s"${lib.title}  ($counts)$filterNote${lib.tag}", decl ++ comp ++ inh ++ extLines.map(_.text))

  private def pageOf(lib: Lib, arg: String, extName: String, filter: String, pageNo: Int, inherited: Boolean, ext: Vector[Extensions.Line]): String =
    val (header, lines) = linesOf(lib, filter, inherited, ext)
    TypeDescription.paginate(header, lines, pageNo, TypeDescription.callText("describe", arg, filter, inherited),
      if inherited then Vector(Extensions.footer(extName)) else Vector.empty)

  private def libOfName(name: String): Option[Lib] =
    parseType(name).flatMap(t => locateByName(t.head).flatMap(l => libFor(l, t.args)))

  // ---- entry points -----------------------------------------------------------------------------------------------

  /** None when no library type matches the name (so the caller can report a miss). */
  def byName(name: String, filter: String = "", pageNo: Int = 1, inherited: Boolean = true, ext: => Vector[Extensions.Line] = Vector.empty): Option[String] =
    libOfName(name).map(pageOf(_, name, name, filter, pageNo, inherited, ext))

  /** The static view of a runtime class; None only when nothing can be read from it. */
  def byClass(runtime: Class[?], filter: String = "", pageNo: Int = 1, inherited: Boolean = true, ext: String => Vector[Extensions.Line] = _ => Vector.empty): Option[String] =
    val view = staticView(runtime)
    libFor(locateClass(view), Vector.empty).map(pageOf(_, view.getName, view.getName, filter, pageNo, inherited, ext(view.getName)))

  /** Java-reflection view of a runtime class, bypassing TASTy: the fallback path, exposed so tests can pin it. */
  def byReflection(c: Class[?], filter: String = "", pageNo: Int = 1, inherited: Boolean = true): String =
    pageOf(reflectLib(c, Vector.empty), c.getName, c.getName, filter, pageNo, inherited, Vector.empty)

  /** Every member line, unpaginated; the pages of byName concatenate to exactly this. */
  def entries(name: String, filter: String = "", inherited: Boolean = true, ext: Vector[Extensions.Line] = Vector.empty): Vector[String] =
    libOfName(name).map(linesOf(_, filter, inherited, ext)._2).getOrElse(Vector.empty)

  /** Public non-constructor members (declared, then inherited; companion side when objectSide) of a library type given as text. */
  def membersOf(typeText: String, objectSide: Boolean = false): Option[Vector[Member]] =
    libOfName(typeText).map { lib =>
      (if objectSide && lib.companion.nonEmpty then lib.companion else lib.declared ++ lib.inherited).filter(_.word != "new")
    }

  /** The members of a library type (as the compiler printed it, e.g. "(String, Int)") nearest to a wrong member name. */
  def near(typeText: String, wrong: String, n: Int = 5, objectSide: Boolean = false): String =
    if parseType(typeText).exists(_.head == "Unit") then "Unit has no members: the call returned nothing (ctx, show and println print and return Unit); use the value it was printing from"
    else nearMembers(typeText, wrong, n, objectSide)

  private def nearMembers(typeText: String, wrong: String, n: Int, objectSide: Boolean): String =
    libOfName(typeText).map { lib =>
      val members = if objectSide && lib.companion.nonEmpty then lib.companion else lib.declared ++ lib.inherited
      val usable = members.filter(_.word != "new")
      val names = usable.map(_.name)
      val close = TypeDescription.nearest(wrong, names, n, maxDistance = math.max(2, wrong.length / 3))
      // nothing close: the type's own members (a tuple's _1, _2) say more than far names from its parents
      val own = (if objectSide && lib.companion.nonEmpty then lib.companion else lib.declared).filter(_.word != "new").map(_.name).distinct.take(n)
      val closest = if close.nonEmpty then close else if own.nonEmpty then own else TypeDescription.nearest(wrong, names, n)
      // a "+" on a non-String value is string concatenation: toString (hidden as boilerplate elsewhere) is the fix
      val concat = if wrong == "+" then Vector("def toString: String") else Vector.empty
      val lines = (concat ++ closest.flatMap(c => usable.filter(_.name == c).map(_.text("")).distinct.take(2))).distinct
      if lines.isEmpty then "" else s"members of ${shorten(typeText.trim)} near ${"\"" + wrong + "\""}:\n${lines.mkString("\n")}"
    }.getOrElse("")