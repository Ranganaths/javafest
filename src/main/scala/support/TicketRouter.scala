package support

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.typesafe.TypeSafe
import zio.*
import zio.http.Client
import zio.http.URL.decode

/**
 * A customer support ticket arriving at the help desk.
 */
final case class Ticket(id: String, subject: String, body: String)

/**
 * The routing decision the decision model makes about a ticket.
 *
 * The model never writes prose. It answers the three typed questions we asked
 * it, and ordinary Scala code turns those answers into an action.
 */
final case class Routing(
  department: String,
  priority:   String,   // "low" | "medium" | "high"
  needsHuman: Boolean,  // true  -> escalate to a human agent
  confidence: Double,   // how sure the model is about the department
)

object TicketRouter:

  /** Which team owns which kind of problem. */
  val departments: ChoiceCriteria =
    ChoiceCriteria(
      "billing"   -> "Payment, subscription, invoice or refund questions",
      "technical" -> "Bugs, outages, errors or integration problems",
      "account"   -> "Login, password, permissions or account settings",
      "sales"     -> "Pricing plans, upgrading, quotes or new purchases"
    ).fold(e => throw new IllegalArgumentException(e), identity)

  /** An ordered rubric: position in the list is the level. */
  val urgency: ScoreCriteria =
    ScoreCriteria(
      "Low: a general question with no time pressure",
      "Medium: the customer is blocked but patient",
      "High: the customer is blocked and losing money or time now"
    ).fold(e => throw new IllegalArgumentException(e), identity)

  /** The threshold above which we stop trusting the routing and call a human. */
  val HumanEscalationThreshold = 0.80

  /** The probability mass a level needs before we treat it as the priority. */
  val UrgentProbabilityThreshold = 0.60

  /** One round-trip: state in, typed decisions out. */
  def decide(ticket: Ticket): ZIO[DecisionModel, Decisions.Error, Routing] =
    val state = s"Subject: ${ticket.subject}\n\n${ticket.body}"

    ask(
      state,
      (
        department = Question.Choice("Which team should handle this ticket?", departments),
        urgency    = Question.Score("How urgent is this ticket?", urgency),
        needsHuman = Question.Noul(
          "Does this ticket need a human agent rather than an automated reply?"
        ),
      ),
    ).answers.map: answers =>
      val confidence = answers.department.confidence.unwrap

      // Threshold on the *probability of the top level*, not on the expected
      // score. The expected score averages the whole distribution, so one
      // confident "High" gets dragged down by the tail: a production outage
      // that puts 0.77 on "High" still scores only 1.64, because the other
      // 0.23 is spread over Low and Medium. Reading the level probabilities
      // says what the model actually believes.
      val urgencyProbs = answers.urgency.probabilities
      val highProb     = urgencyProbs.get(2).map(_.unwrap).getOrElse(0.0)
      val medProb      = urgencyProbs.get(1).map(_.unwrap).getOrElse(0.0)

      Routing(
        department = answers.department.choice,
        priority =
          if highProb >= UrgentProbabilityThreshold then "high"
          else if medProb >= UrgentProbabilityThreshold then "medium"
          else "low",
        needsHuman = answers.needsHuman.unwrap >= HumanEscalationThreshold || confidence < HumanEscalationThreshold,
        confidence = confidence,
      )

  /** The tickets we triage by default. */
  val sampleTickets: List[Ticket] = List(
    Ticket(
      "T-1042",
      "Charged twice for my subscription",
      "I was charged twice for my subscription this month and my card is overdrawn. " +
        "Please refund the extra charge, I need this sorted today.",
    ),
    Ticket(
      "T-2001",
      "Password reset not working",
      "Hi, I can't log in. I reset my password three times and the email never arrives. Thanks.",
    ),
    Ticket(
      "T-3003",
      "API returning 500 errors",
      "Your API has been returning 500 errors since 09:00. Our production pipeline is down. This is critical.",
    ),
    Ticket(
      "T-4004",
      "Question about pricing tiers",
      "Hello, I'd like to know how much the Team plan costs per seat, and whether annual is cheaper. No rush at all.",
    ),
  )

  /** The full program: triage each ticket, print the decision. */
  val program: ZIO[DecisionModel, Decisions.Error, Unit] =
    // `println` rather than `Console.printLine`: it is synchronous, so the
    // output is flushed before the JVM exits (the async console can lose the
    // last lines when a forked run ends immediately).
    def say(line: String): UIO[Unit] = ZIO.succeed(println(line))

    ZIO.foreach(sampleTickets.zipWithIndex) { (ticket, i) =>
      val header = if i == 0 then "" else "\n"
      ZIO.succeed(println(s"$header--- Ticket ${ticket.id}: ${ticket.subject} ---")) *>
        decide(ticket).flatMap { routing =>
          say(s"  department : ${routing.department}") *>
            say(s"  priority   : ${routing.priority}") *>
            say(s"  confidence : ${"%.2f".format(routing.confidence)}") *>
            say(
              s"  action     : ${if routing.needsHuman then "escalate to human agent" else "auto-reply + route"}"
            )
        }
    }.unit

/**
 * Chooses which System One endpoint to talk to.
 *
 * Both Jev (hosted, paid) and Kev (open weights, self-hosted) speak the same
 * `POST /v1/systemone` protocol, so this is the only place that differs.
 *
 * Environment variables:
 *   - `DECISION_ENDPOINT` — the base URL. Defaults to TypeSafe's hosted API.
 *   - `DECISION_API_KEY`  — the bearer token. Defaults to `TYPESAFE_API_KEY`.
 *   - `DECISION_MODEL`    — the model id. Defaults to `jev-latest`.
 *
 * Examples:
 *   # hosted Jev (the paid service)
 *   DECISION_API_KEY=ts-xxx sbt run
 *
 *   # self-hosted Kev (free, local)
 *   DECISION_ENDPOINT=http://127.0.0.1:8009 \
 *   DECISION_API_KEY=local \
 *   DECISION_MODEL=kev-latest sbt run
 */
object DecisionEndpoint:

  val DefaultEndpoint = "https://api.typesafe.ai"
  val DefaultModel    = "jev-latest"

  /**
   * Builds the provider layer from the environment.
   *
   * The endpoint/model/key are read when the layer is built, so the same
   * artifact runs against the hosted API or a local server.
   */
  val live: URLayer[Client, DecisionModel] =
    ZLayer.scoped {
      ZIO.service[Client].flatMap { client =>
        val endpoint = env("DECISION_ENDPOINT").getOrElse(DefaultEndpoint)
        val apiKey   = env("DECISION_API_KEY").orElse(env("TYPESAFE_API_KEY")).getOrElse("")
        val model    = env("DECISION_MODEL").getOrElse(DefaultModel)

        val url = decode(endpoint).fold(
          e => throw new IllegalArgumentException(s"bad DECISION_ENDPOINT '$endpoint': $e"),
          identity,
        )

        TypeSafe
          .layer(TypeSafe.ApiKey(apiKey), ModelId(model), url)
          .build
          .map(_.get[DecisionModel])
          .provideSome[Scope](ZLayer.succeed(client))
      }
    }

  /** A trimmed, non-empty setting, if it is set.
    *
    * System properties win over environment variables, so a test or a
    * `-D` flag can override the endpoint without touching the process env.
    */
  private def env(name: String): Option[String] =
    Option(java.lang.System.getProperty(name))
      .orElse(sys.env.get(name))
      .map(_.trim)
      .filter(_.nonEmpty)
