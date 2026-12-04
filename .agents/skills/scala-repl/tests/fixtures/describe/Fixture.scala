package fx

trait Shape:
  def area: Double
  def scaled(k: Double): Shape
  def label: String = "shape"

case class Circle(r: Double) extends Shape with Ordered[Circle]:
  def area: Double = 3.14 * r * r
  def scaled(k: Double): Circle = Circle(r * k)
  def diameter: Double = 2 * r
  def compare(that: Circle): Int = r.compare(that.r)

object Marks:
  def add(spans: Set[Int], s: Int): Set[Int] = spans + s
  def add(spans: Set[Int], s: Int, w: Int): Set[Int] = spans + s + w
  def remove(spans: Set[Int], at: Int): Set[Int] = spans - at
  val empty: Set[Int] = Set.empty
  given Ordering[Circle] = Ordering.by(_.r)
  extension (c: Circle) def doubled: Circle = Circle(c.r * 2)
  type Spans = Set[Int]

class Big:
  def m01(x: Int): Option[Int] = Some(x)
  def m02(x: Int): Int = x
  def m03(x: Int): Int = x
  def m04(x: Int): Option[Int] = Some(x)
  def m05(x: Int): Int = x
  def m06(x: Int): Int = x
  def m07(x: Int): Option[Int] = Some(x)
  def m08(x: Int): Int = x
  def m09(x: Int): Int = x
  def m10(x: Int): Option[Int] = Some(x)
  def m11(x: Int): Int = x
  def m12(x: Int): Int = x
  def m13(x: Int): Option[Int] = Some(x)
  def m14(x: Int): Int = x
  def m15(x: Int): Int = x
  def m16(x: Int): Option[Int] = Some(x)
  def m17(x: Int): Int = x
  def m18(x: Int): Int = x
  def m19(x: Int): Option[Int] = Some(x)
  def m20(x: Int): Int = x
  def m21(x: Int): Int = x
  def m22(x: Int): Option[Int] = Some(x)
  def m23(x: Int): Int = x
  def m24(x: Int): Int = x
  def m25(x: Int): Option[Int] = Some(x)
  def m26(x: Int): Int = x
  def m27(x: Int): Int = x
  def m28(x: Int): Option[Int] = Some(x)
  def m29(x: Int): Int = x
  def m30(x: Int): Int = x
