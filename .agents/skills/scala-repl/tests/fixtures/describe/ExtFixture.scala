package fx

final case class Span(from: Int, to: Int)

final case class Label(text: String):
  def upper: String = text.toUpperCase
  def padded(n: Int): String = text.padTo(n, ' ')

trait Show[A]:
  extension (a: A) def show: String

trait Pretty[A]:
  def pretty(a: A): String

object Pretty:
  given Pretty[Span] = s => s"<${s.from}..${s.to}>"
  extension [A](a: A)(using p: Pretty[A]) def prettyPrint: String = p.pretty(a)

object Span:
  extension (s: Span) def length: Int = s.to - s.from
  extension (s: Span)
    def shifted(by: Int): Span = Span(s.from + by, s.to + by)
    def covers(i: Int): Boolean = i >= s.from && i < s.to
  given Show[Span] with
    extension (a: Span) def show: String = s"${a.from}-${a.to}"

object Syntax:
  extension (s: String) def toTitle: String = s.capitalize
  extension [A](xs: List[A]) def second: Option[A] = xs.drop(1).headOption
  implicit class RichSpan(val s: Span) extends AnyVal:
    def mid: Int = (s.from + s.to) / 2

opaque type Meters = Double
object Meters:
  def apply(d: Double): Meters = d
  extension (m: Meters) def value: Double = m
  given Show[Meters] with
    extension (m: Meters) def show: String = s"${m}m"

object Conversions:
  given Conversion[Span, Label] = s => Label(s"${s.from}")