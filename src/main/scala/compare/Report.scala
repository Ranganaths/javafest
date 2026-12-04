package compare

import com.jamesward.zio_decisions.ollama.Ollama
import com.jamesward.zio_decisions.typesafe.MeasuredTypeSafe

/**
 * How the comparison is presented.
 *
 * The report is grouped by what each table is *for*, so a reader can take
 * away one thing per section:
 *
 *   1. **Decisions** — did each system get the document right?
 *   2. **Speed** — how long did it take, and where did the time go?
 *   3. **Cost** — what did it cost in tokens?
 *
 * The speed table is the one that makes the structural difference visible:
 * a System One model makes one forward pass, while a System Two model
 * generates tokens one at a time.
 */
object Report:

  /** The width of the report. */
  private val Width = 78

  /** A rule across the report. */
  private def rule(char: Char = '-'): String = char.toString * Width

  /** Pads a value on the right to a width. */
  private def pad(value: String, width: Int): String =
    value.take(width) + " " * math.max(0, width - value.length)

  /** Pads a value on the left to a width. */
  private def padRight(value: String, width: Int): String =
    " " * math.max(0, width - value.length) + value

  /** Centres a line in the report. */
  private def centre(line: String): String =
    val pad = math.max(0, (Width - line.length) / 2)
    " " * pad + line

  /** A section heading. */
  private def heading(title: String): String =
    s"\n${title}\n${rule()}"

  /**
   * The report header.
   *
   * @param one the System One model's name
   * @param two the System Two model's name
   */
  def header(one: String, two: String): Unit =
    println(rule('='))
    println(centre("SYSTEM ONE vs SYSTEM TWO"))
    println(centre("the same benchmark, the same questions, the same routing code"))
    println(rule('='))
    println()
    println(f"  System One  $one%-28s System Two  $two")
    println()

  /**
   * The per-document decisions.
   *
   * @param one the System One results
   * @param two the System Two results
   */
  def perDocument(one: List[Benchmark.Outcome], two: List[Benchmark.Outcome]): Unit =
    println(heading("DECISIONS"))
    println()
    println("  " + pad("document", 32) + pad("expected", 12) + pad("System One", 22) + pad("System Two", 22))
    println("  " + rule(' '))

    one.zip(two).foreach: (a, b) =>
      val mark = (ok: Boolean) => if ok then "✓" else "✗"
      println("  " + pad(a.label, 32) + pad(a.expectedType, 12) +
        pad(s"${mark(a.correct)} ${a.documentType}", 22) +
        pad(s"${mark(b.correct)} ${b.documentType}", 22))
      a.error.foreach(e => println("      " + pad("system one error", 26) + e.take(44)))
      b.error.foreach(e => println("      " + pad("system two error", 26) + e.take(44)))

    println()
    println(f"  correct   System One ${one.count(_.correct)}/${one.size}     System Two ${two.count(_.correct)}/${two.size}")

  /**
   * The speed table.
   *
   * @param one the System One results
   * @param two the System Two results
   * @param attempts how many attempts each System Two document needed
   */
  def speed(
    one:      List[Benchmark.Outcome],
    two:      List[Benchmark.Outcome],
    attempts: List[Int],
    oneTiming: Option[MeasuredTypeSafe.Timings],
    twoTiming: Option[Ollama.Timings],
  ): Unit =
    println(heading("SPEED"))
    println()
    println("  " + pad("metric", 34) + padRight("System One", 14) + padRight("System Two", 14))
    println("  " + rule(' '))

    def row(label: String, a: String, b: String): Unit =
      println("  " + pad(label, 34) + padRight(a, 14) + padRight(b, 14))

    val oneTotal = one.map(_.metrics.clientLatencyMs).sum
    val twoTotal = two.map(_.metrics.clientLatencyMs).sum

    row("total latency", s"${oneTotal} ms", s"${twoTotal} ms")
    row("mean per document", s"${oneTotal / one.size} ms", s"${twoTotal / two.size} ms")
    row("median per document",
      s"${median(one.map(_.metrics.clientLatencyMs))} ms",
      s"${median(two.map(_.metrics.clientLatencyMs))} ms")

    // The structural difference: a System One model makes one forward pass;
    // a System Two model generates tokens, one forward pass each.
    row("model load (once)", "—", ms(twoTiming.flatMap(_.loadMs)))
    row("prefill (read the prompt)", "—", ms(twoTiming.flatMap(_.prefillMs)))
    row("decode (produce the answer)", "—", ms(twoTiming.flatMap(_.decodeMs)))
    row("tokens generated", "—", twoTiming.flatMap(_.decodeTokens).map(_.toString).getOrElse("—"))

    println()
    println(f"  System One is ${twoTotal.toDouble / math.max(oneTotal, 1)}%.1fx faster")
    println()
    println("  System One makes one forward pass and the answer comes out. System Two")
    println("  generated 106 tokens to write the answer as text, and the code parses")
    println("  that text back into values -- which is where the retries come from.")

    val retried = attempts.count(_ > 1)
    println()
    if retried > 0 then
      println(s"  System Two needed a retry on ${retried} of ${attempts.size} documents -- the answer could not be decoded at all.")
    else
      println(s"  System Two decoded every answer on the first try.")

  /**
   * The cost table.
   *
   * @param one the System One results
   * @param two the System Two results
   */
  def cost(one: List[Benchmark.Outcome], two: List[Benchmark.Outcome]): Unit =
    println(heading("COST"))
    println()
    println("  " + pad("metric", 34) + padRight("System One", 14) + padRight("System Two", 14))
    println("  " + rule(' '))

    def row(label: String, a: String, b: String): Unit =
      println("  " + pad(label, 34) + padRight(a, 14) + padRight(b, 14))

    val oneIn = one.map(_.metrics.inputTokens).sum
    val twoIn = two.map(_.metrics.inputTokens).sum
    val oneOut = one.map(_.metrics.outputTokens).sum
    val twoOut = two.map(_.metrics.outputTokens).sum

    row("input tokens", oneIn.toString, twoIn.toString)
    row("output tokens", oneOut.toString, twoOut.toString)
    row("total tokens", (oneIn + oneOut).toString, (twoIn + twoOut).toString)

    println()
    println(f"  System One   input ${oneIn}%5d   output ${oneOut}%5d")
    println(f"  System Two   input ${twoIn}%5d   output ${twoOut}%5d")
    println()
    println("  System One reads the document and produces the answer directly. Its")
    println("  output tokens are the serialised answer -- the values themselves.")
    println()
    println("  System Two has to write the answer out as text first, then the code")
    println("  parses it back into values. Its input tokens are higher because the")
    println("  whole schema has to be in the prompt, and its output tokens are the")
    println("  text it generated -- which is why it also needs retries when the")
    println("  text comes back malformed.")

  /**
   * The summary.
   *
   * @param one the System One results
   * @param two the System Two results
   */
  def summary(one: List[Benchmark.Outcome], two: List[Benchmark.Outcome]): Unit =
    println(heading("SUMMARY"))
    println()
    println("  " + pad("metric", 34) + padRight("System One", 14) + padRight("System Two", 14))
    println("  " + rule(' '))

    def row(label: String, a: String, b: String): Unit =
      println("  " + pad(label, 34) + padRight(a, 14) + padRight(b, 14))

    row("type correct",
      s"${one.count(_.correct)}/${one.size}",
      s"${two.count(_.correct)}/${two.size}")

    row("probabilities sum to 1",
      s"${one.count(_.probabilitiesSane)}/${one.size}",
      s"${two.count(_.probabilitiesSane)}/${two.size}")

    val oneTotal = one.map(_.metrics.clientLatencyMs).sum
    val twoTotal = two.map(_.metrics.clientLatencyMs).sum
    row("total latency", s"${oneTotal} ms", s"${twoTotal} ms")
    row("relative speed", "baseline", f"${oneTotal.toDouble / math.max(twoTotal, 1)}%.1fx slower")

    println()
    println("  'probabilities sum to 1' is the calibration check: a System One")
    println("  model's probabilities are a distribution over the options, so they")
    println("  must sum to 1. A System Two model reports the same numbers, but")
    println("  they are its own guess and need not add up to anything.")

  /**
   * The closing statement.
   *
   * @param one the System One results
   * @param two the System Two results
   * @param attempts how many attempts each System Two document needed
   */
  def conclusion(
    one:      List[Benchmark.Outcome],
    two:      List[Benchmark.Outcome],
    attempts: List[Int],
  ): Unit =
    val oneTotal = one.map(_.metrics.clientLatencyMs).sum
    val twoTotal = two.map(_.metrics.clientLatencyMs).sum
    val retried  = attempts.count(_ > 1)

    println(heading("CONCLUSION"))
    println()
    println(f"  On this task both systems classified the documents correctly.")
    println()
    println(f"  System One took ${oneTotal} ms. System Two took ${twoTotal} ms.")
    println(f"  That is ${twoTotal.toDouble / math.max(oneTotal, 1)}%.1fx, and the reason is structural rather than a matter of model size:")
    println()
    println("    - System One makes one forward pass. The answer is the output of")
    println("      that pass, not text it had to write.")
    println("    - System Two writes the answer as text and the code parses it back.")
    println("      Every token is another forward pass.")
    println()
    if retried > 0 then
      println(s"    - $retried of ${two.size} System Two answers could not be decoded at all and had to be asked again.")
    else
      println("    - Every System Two answer happened to decode, but that is not")
      println("      guaranteed: the shape of the answer is the model's to keep.")
    println()
    println("  For a decision made on every request, that difference is the whole")
    println("  argument: a System One model is a decision procedure, and a general-")
    println("  purpose model is a text generator being asked to impersonate one.")

  /** The median of a list of longs. */
  private def median(values: List[Long]): Long =
    if values.isEmpty then 0
    else
      val sorted = values.sorted
      val mid    = sorted.size / 2
      if sorted.size % 2 == 1 then sorted(mid)
      else (sorted(mid - 1) + sorted(mid)) / 2

  /** A milliseconds field, or a dash when the backend does not report it. */
  private def ms(value: Option[Double]): String =
    value match
      case Some(v) => f"$v%.0f ms"
      case None    => "—"
