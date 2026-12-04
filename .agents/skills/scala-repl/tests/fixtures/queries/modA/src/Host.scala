package q

object Host:
  def start(): Unit = handle(Marks.empty)

  def handle(m: Marks): Unit =
    val r = step(m)
    println(r.size)

  private def step(m: Marks): Marks =
    Marks.add(m, 1)

  def unrelated(): Int = 3

  val seeded = List(1, 2).map(x => Marks.empty.add(x))

  def both(): Unit =
    val a = step(Marks.empty)
    val b = step(Marks.empty)
    println(a.size + b.size)

  def pluginRun(p: Plugin): Int = p.run()
  def multi(
      a: Marks
  ): Marks =
    a.add(1)
