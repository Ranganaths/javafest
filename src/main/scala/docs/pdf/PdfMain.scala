package docs.pdf

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.typesafe.TypeSafe
import zio.*
import zio.http.Client
import zio.http.URL.decode

/**
 * Runs the PDF example.
 *
 * The pipeline is:
 *
 *   1. build the sample PDFs in memory (no files in the repository),
 *   2. read the text out of each one locally with PDFBox,
 *   3. send that text to the System One model as the *state*,
 *   4. let the typed answers drive a routing decision.
 *
 * Step 2 is the point of the example. The model never sees the PDF; it sees
 * the text, and it sees only the text you chose to send.
 */
object PdfMain extends ZIOAppDefault:

  override def run: ZIO[Any, Throwable, Unit] =
    program
      .mapError(_.asInstanceOf[Throwable])
      .provide(
        ZLayer.make[DecisionModel](
          Client.default,
          DecisionEndpoint.live,
        )
      )

  /** The whole run: parse every sample PDF, then triage the ones with text. */
  val program: ZIO[DecisionModel, Decisions.Error, Unit] =
    for
      parsed <- ZIO.foreach(SamplePdfs.samples)(sample =>
        ZIO.attempt {
          val extracted = PdfReader.extract(sample.bytes)
          val text      = PdfReader.normalise(extracted.text)
          (sample, extracted, text)
        }.mapError(e => Decisions.Error.Unexpected(zio.http.Status.InternalServerError, e.getMessage))
      )
      // A PDF with no text layer has nothing to ask about. Sending it would
      // ask the model to judge an empty document, so it goes to OCR instead.
      results <- ZIO.foreach(parsed) { case (sample, extracted, text) =>
        if extracted.isEmpty then
          ZIO.succeed {
            println(s"--- ${sample.name} ---")
            println(s"  ${sample.description}")
            println(s"  pages      : ${extracted.pageCount}")
            println(s"  text chars : ${extracted.charCount}")
            println("  no text layer: this looks like a scan")
            println("  action     : route to OCR (not sent to the model)")
          }
        else
          DocumentTriage.triage(text).map { triage =>
            println(s"--- ${sample.name} ---")
            println(s"  ${sample.description}")
            println(s"  pages      : ${extracted.pageCount}")
            println(s"  text chars : ${extracted.charCount}")
            println(s"  type       : ${triage.documentType}")
            println(s"  urgency    : ${triage.urgency}")
            println(s"  confidence : ${"%.2f".format(triage.confidence)}")
            println(s"  escalate   : ${"%.2f".format(triage.escalateProbability)}")
            println(s"  action     : ${if triage.needsHuman then "escalate to a person" else "auto-process"}")
          }
      }
    yield ()

  /**
   * Chooses which System One endpoint to talk to.
   *
   * Identical in shape to the support-ticket example: the hosted Jev API and
   * a self-hosted Kev server speak the same `POST /v1/systemone` protocol,
   * so swapping between them is a config change.
   *
   * Environment variables (a system property of the same name wins):
   *   - `DECISION_ENDPOINT` — the base URL. Defaults to TypeSafe's hosted API.
   *   - `DECISION_API_KEY`  — the bearer token. Defaults to `TYPESAFE_API_KEY`.
   *   - `DECISION_MODEL`    — the model id. Defaults to `jev-latest`.
   */
  object DecisionEndpoint:

    val DefaultEndpoint = "https://api.typesafe.ai"
    val DefaultModel    = "jev-latest"

    /** Builds the provider layer from the environment. */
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

    /** A trimmed, non-empty setting, if it is set. */
    private def env(name: String): Option[String] =
      Option(java.lang.System.getProperty(name))
        .orElse(sys.env.get(name))
        .map(_.trim)
        .filter(_.nonEmpty)
