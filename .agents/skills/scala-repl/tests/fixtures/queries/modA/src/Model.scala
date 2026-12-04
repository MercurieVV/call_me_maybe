package q

enum Conflict:
  case Ping
  case Dup(id: Int, name: String)
  case Gone(reason: String)

sealed trait Shape
final case class Circle(r: Double, label: String) extends Shape
final case class Sq(side: Double) extends Shape

trait Plugin:
  def run(): Int
class BasePlugin extends Plugin:
  def run(): Int = 1
class FancyPlugin extends BasePlugin:
  override def run(): Int = 2

class Marks(val items: Vector[Int]):
  def add(m: Int): Marks = new Marks(items :+ m)
  def remove(m: Int): Marks = new Marks(items.filterNot(_ == m))
  def size: Int = items.size

object Marks:
  def empty: Marks = new Marks(Vector.empty)
  def add(a: Marks, b: Int): Marks = a.add(b)
