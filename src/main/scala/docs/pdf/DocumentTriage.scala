package docs.pdf

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import zio.*

/**
 * Triages a document with a System One model.
 *
 * The shape is the same as the support-ticket example: send the document's
 * text as the *state*, ask a few *typed* questions in one round-trip, and
 * let ordinary Scala code turn the answers into a decision.
 *
 * The difference is where the text comes from. A ticket arrives as text
 * already; a PDF is read locally first (see [[PdfReader]]) and only the
 * extracted text becomes the state.
 */
object DocumentTriage:

  /** What kind of document this is. */
  val documentTypes: ChoiceCriteria =
    ChoiceCriteria(
      "invoice"   -> "A bill for goods or services, with amounts owed and payment terms",
      "contract"  -> "An agreement between two parties, with obligations, terms and legal clauses",
      "report"    -> "A statement of findings or results, such as a financial or audit report",
      "receipt"   -> "Confirmation that a payment was already made",
      "other"     -> "Anything else, including documents that do not fit the categories above",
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

  /** The triage decision for one document. */
  final case class Triage(
    documentType: String,
    urgency:      String,   // "low" | "medium" | "high"
    needsHuman:   Boolean,
    confidence:   Double,
    /** The model's reason-free verdict on "is this one worth a person?" */
    escalateProbability: Double,
  )

  /**
   * Asks the model about one document's text.
   *
   * Three questions, one round-trip:
   *
   *   - `documentType` — a Choice over the kinds of document we accept.
   *   - `urgency` — a Score over a three-level rubric.
   *   - `needsHuman` — a Noul, the model's own opinion on whether this
   *     document deserves a person.
   *
   * The NamedTuple keys are the wire question ids *and* the field names of
   * the result, so `answers.documentType` is a `ChoiceAnswer` and
   * `answers.urgency` is a `ScoreAnswer`, both known at compile time.
   *
   * @param text the extracted document text
   * @return the triage decision
   */
  def triage(text: String): ZIO[DecisionModel, Decisions.Error, Triage] =
    ask(
      text,
      (
        documentType = Question.Choice("What kind of document is this?", documentTypes),
        urgency      = Question.Score("How much attention does this document need?", urgency),
        needsHuman   = Question.Noul(
          "Does this document contain something that a person should review before it is acted on?"
        ),
      ),
    ).answers.map: answers =>
      val confidence   = answers.documentType.confidence.unwrap
      val escalate    = answers.needsHuman.unwrap

      // Read the level probabilities, not the expected score. The expected
      // score is the probability-weighted mean, so one confident "Critical"
      // gets dragged down by the tail and a `score >= 2.0` threshold calls
      // it "medium". The distribution is what the model actually believes.
      val levelProbs = answers.urgency.probabilities
      val highProb   = levelProbs.get(2).map(_.unwrap).getOrElse(0.0)
      val medProb    = levelProbs.get(1).map(_.unwrap).getOrElse(0.0)

      Triage(
        documentType = answers.documentType.choice,
        urgency =
          if highProb >= UrgentProbabilityThreshold then "high"
          else if medProb >= UrgentProbabilityThreshold then "medium"
          else "low",
        needsHuman = escalate >= EscalationThreshold || confidence < EscalationThreshold,
        confidence = confidence,
        escalateProbability = escalate,
      )
