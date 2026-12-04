package q

trait Sink:
  def put(x: Int): Int

class FileSink extends Sink:
  def put(x: Int): Int = Vault.store(x)

object Vault:
  def store(x: Int): Int = x * 2

object Pipeline:
  def drive(s: Sink): Int = s.put(1)
  def boot(): Int = drive(new FileSink)
  def mapAll(): List[Int] = List(1, 2).map(Vault.store)

object Ctx:
  given limit: Int = Vault.store(5)
  def scaled(x: Int)(using n: Int): Int = x * n
  def useGiven(): Int = scaled(2)

enum Msg:
  case Save(n: Int)
  case Drop

object Emitter:
  def emit(): Msg = Msg.Save(3)

object Reducer:
  def reduce(m: Msg): Int = m match
    case Msg.Save(n) => Vault.store(n)
    case Msg.Drop => 0

object Gap:
  def start(): Int = Mid.one()
object Mid:
  def one(): Int = 1
object Tail:
  def run(): Int = Vault.store(9)
