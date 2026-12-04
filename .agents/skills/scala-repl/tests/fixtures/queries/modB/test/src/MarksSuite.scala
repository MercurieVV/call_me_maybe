package q

object MarksSuite:
  def check(): Unit =
    val m: Marks = Marks.empty
    println(m.add(1).size)
    println(Other.mk())
    println(Circle(2.0, "t"))
