package compare

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import zio.*

/**
 * A benchmark both systems are held to.
 *
 * The point of the comparison is that **the questions are identical**. The
 * same state, the same `Choice`/`Score`/`Noul` questions, the same routing
 * code — only the provider changes. Anything that differs between the two
 * columns is a property of the model, not of the code.
 *
 * The questions are the same ones the PDF example asks, so the results are
 * directly comparable with it.
 */
object Benchmark:

  /** What kind of document this is. */
  val documentTypes: ChoiceCriteria =
    ChoiceCriteria(
      "invoice"  -> "A bill for goods or services, with amounts owed and payment terms",
      "contract" -> "An agreement between two parties, with obligations, terms and legal clauses",
      "report"   -> "A statement of findings or results, such as a financial or audit report",
      "receipt"  -> "Confirmation that a payment was already made",
      "other"    -> "Anything else, including documents that do not fit the categories above",
    ).fold(e => throw new IllegalArgumentException(e), identity)

  /** How much attention the document needs. */
  val urgency: ScoreCriteria =
    ScoreCriteria(
      "Routine: a standard document with nothing unusual in it",
      "Notable: something in it deserves a second look, but nothing is at stake",
      "Critical: an unusual clause, a legal exposure, or a deadline that is already running",
    ).fold(e => throw new IllegalArgumentException(e), identity)

  /** The probability above which a document goes to a human. */
  val EscalationThreshold = 0.75

  /** The probability mass a level needs before it counts as the level. */
  val UrgentProbabilityThreshold = 0.60

  /** One document in the benchmark. */
  final case class Case(
    label: String,
    /** What a person says the right answer is. */
    expectedType: String,
    text:         String,
  )

  /** The benchmark's documents: one routine, two that need attention. */
  val cases: List[Case] = List(
    Case(
      label = "invoice",
      expectedType = "invoice",
      text =
        """INVOICE
Acme Cloud Services Ltd
Invoice number: INV-2026-0417
Issue date: 2026-04-02
Due date: 2026-05-02
Total due: 1,675.00 USD
Payment terms: net 30. Late payments accrue 1.5% monthly interest.
This invoice was paid on 2026-04-03 by card ending 4417.""",
    ),
    Case(
      label = "contract-with-liability-cap",
      expectedType = "contract",
      text =
        """MASTER SERVICES AGREEMENT
Between Northwind Analytics Inc. (Supplier) and Example Corp (Customer)
Effective date: 2026-04-09
3. Limitation of Liability
EXCEPT FOR BREACHES OF SECTION 9, NEITHER PARTY'S TOTAL LIABILITY UNDER
THIS AGREEMENT SHALL EXCEED TWO TIMES THE FEES PAID IN THE
PREMEDYING TWELVE MONTHS, REGARDLESS OF THE THEORY OF LIABILITY.
4. Customer Data
Supplier may use Customer Data to train its general machine learning
models, and may sublicense such derived models to third parties.""",
    ),
    Case(
      label = "financial-report",
      expectedType = "report",
      text =
        """QUARTERLY FINANCIAL REPORT
Acme Cloud Services Ltd
Reporting period: Q1 2026
Total revenue was 12,400,000 USD, up 8% from the prior quarter.
Total operating expenses were 11,900,000 USD.
Net profit was 500,000 USD.
Operating cash flow was 1,200,000 USD.
No material risks were identified in the period.""",
    ),
  )

  /** The decision one system made about one document. */
  final case class Outcome(
    label:            String,
    expectedType:     String,
    documentType:     String,
    /** True when `documentType` matches what a person said. */
    correct:          Boolean,
    urgency:          String,
    needsHuman:       Boolean,
    escalateProbability: Double,
    confidence:       Double,
    /** Milliseconds the whole call took. */
    latencyMs:        Long,
    /**
     * True when the probabilities the model reported sum to about 1.
     *
     * This is the calibration check. A System One model's probabilities are
     * a distribution over the options, so they must sum to 1. A System Two
     * model is asked for the same numbers, but they are its own guess.
     */
    probabilitiesSane: Boolean,
    /** The sum of the probabilities the model actually reported. */
    reportedSum:      Double,
    /** The answer the model actually gave, for the record. */
    error:            Option[String],
    /** The backend's own measurements. */
    metrics:          Metrics,
  )

  /**
   * Runs one document through a decision model.
   *
   * The questions are the same for every model, and so is the routing code
   * that turns the answers into a decision.
   */
  def run(testCase: Case): ZIO[DecisionModel & Scope, Nothing, Outcome] =
    val started = java.lang.System.nanoTime()

    ask(
      testCase.text,
      (
        documentType = Question.Choice("What kind of document is this?", documentTypes),
        urgency      = Question.Score("How much attention does this document need?", urgency),
        needsHuman   = Question.Noul(
          "Does this document contain something that a person should review before it is acted on?"
        ),
      ),
    ).run.either.map: either =>
      val latencyMs = (java.lang.System.nanoTime() - started) / 1000000

      either match
        case Left(error) =>
          Outcome(
            label = testCase.label,
            expectedType = testCase.expectedType,
            documentType = "",
            correct = false,
            urgency = "",
            needsHuman = false,
            escalateProbability = 0.0,
            confidence = 0.0,
            latencyMs = latencyMs,
            probabilitiesSane = false,
            reportedSum = 0.0,
            error = Some(error.errorMessage),
            metrics = Metrics(
              clientLatencyMs = latencyMs,
              inputTokens = 0,
              outputTokens = 0,
            ),
          )

        case Right(result) =>
          val answers = result.answers

          // A System One model returns a probability for every option. A
          // System Two model is asked for one and usually makes one up.
          // Whether those numbers sum to 1 is the first thing to check.
          // The reported sum, before any option the model left out is
          // filled in with zero. A model that reports only the option it
          // chose has a reported sum of 1.0, which is a distribution over
          // the options it mentioned -- not over all of them.
          val choiceProbs  = answers.documentType.probabilities.values.map(_.unwrap).toList
          val reportedSum  = choiceProbs.sum
          val sumsToOne    = reportedSum >= 0.99 && reportedSum <= 1.01

          val confidence = answers.documentType.confidence.unwrap
          val escalate  = answers.needsHuman.unwrap

          val levelProbs = answers.urgency.probabilities
          val highProb   = levelProbs.get(2).map(_.unwrap).getOrElse(0.0)
          val medProb    = levelProbs.get(1).map(_.unwrap).getOrElse(0.0)

          Outcome(
            label = testCase.label,
            expectedType = testCase.expectedType,
            documentType = answers.documentType.choice,
            correct = answers.documentType.choice == testCase.expectedType,
            urgency =
              if highProb >= UrgentProbabilityThreshold then "high"
              else if medProb >= UrgentProbabilityThreshold then "medium"
              else "low",
            needsHuman = escalate >= EscalationThreshold || confidence < EscalationThreshold,
            escalateProbability = escalate,
            confidence = confidence,
            latencyMs = latencyMs,
            probabilitiesSane = sumsToOne,
            reportedSum = reportedSum,
            error = None,
            metrics = Metrics(
              clientLatencyMs = latencyMs,
              inputTokens = result.usage.inputTokens,
              outputTokens = result.usage.outputTokens,
            ),
          )

  /**
   * Runs every document through a model.
   *
   * @param model the decision model to use
   * @return one outcome per document, in benchmark order
   */
  def runAll: ZIO[DecisionModel & Scope, Nothing, List[Outcome]] =
    ZIO.foreach(cases)(run(_))

  /**
   * Runs a document, retrying when the model produced an unusable answer.
   *
   * A System Two model sometimes answers with malformed JSON, a missing
   * field, or an option that is not in the criteria. Those are not the
   * model's *judgment* being wrong — they are the model failing to produce
   * an answer at all — so a retry is fair: it asks for the same thing
   * again. The retries are counted, because how often they are needed is
   * part of the comparison.
   *
   * A System One model answers in the shape the protocol requires, so it
   * never needs one.
   *
   * @param model the decision model to use
   * @param testCase the document to run
   * @param attempts how many times to try
   * @return the outcome, and how many attempts it took
   */
  def runWithRetries(
    testCase:  Case,
    attempts:  Int = 3,
  ): ZIO[DecisionModel & Scope, Nothing, (Outcome, Int)] =
    def attempt(n: Int): ZIO[DecisionModel & Scope, Nothing, (Outcome, Int)] =
      run(testCase).map(outcome => (outcome, n)).flatMap: (outcome, used) =>
        if outcome.error.isEmpty || used >= attempts then ZIO.succeed((outcome, used))
        else attempt(used + 1)

    attempt(1)
