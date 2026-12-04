package q

import q.Marks

object Other:
  def run(): Unit = Host.start()
  def add(x: Int): Int = x + 1
  def mk(): Circle = Circle(1.0, "a")
  def keep(m: Marks): Marks = m
  def twice(): Int = add(add(1))
  def viaPlugin(): Int = Host.pluginRun(new FancyPlugin)
