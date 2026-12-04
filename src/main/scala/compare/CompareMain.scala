package compare

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.ollama.Ollama
import com.jamesward.zio_decisions.typesafe.{MeasuredTypeSafe, TypeSafe}
import zio.*
import zio.http.{Client, ZClient}

/**
 * Compares a System One model against a System Two model on the same task.
 *
 * The two systems are held to the same interface — the same questions, the
 * same routing code — so the difference between the columns is a property
 * of the models, not of the code.
 *
 * | System One | System Two |
 * |---|---|
 * | Kev (self-hosted) or Jev (hosted) | llama3.2 via Ollama |
 * | `POST /v1/systemone` | `POST /api/chat` with a JSON schema |
 * | one forward pass, calibrated probabilities | tokens generated, self-reported numbers |
 */
object CompareMain extends ZIOAppDefault:

  override def run: ZIO[Any, Throwable, Unit] =
    program
      .provide(
        ZLayer.make[Client](clientLayer),
      )

  /** The comparison itself. */
  val program: ZIO[Client, Nothing, Unit] =
    ZIO.scoped:
      for
        client <- ZIO.service[Client]

        // Each model publishes its own timings here: the numbers the
        // backend reports about itself, rather than what the client saw.
        oneTimings <- Ref.make(Option.empty[MeasuredTypeSafe.Timings])
        twoTimings <- Ref.make(Option.empty[Ollama.Timings])

        systemOne <- systemOneModel(client, oneTimings)
        systemTwo <- systemTwoModel(client, twoTimings)

        _ <- ZIO.succeed(Report.header(systemOneModelName, systemTwoModelName))

        oneResults <- Benchmark.runAll.provideSome[Scope](ZLayer.succeed(systemOne))
        twoResults <- ZIO
          .foreach(Benchmark.cases)(Benchmark.runWithRetries(_))
          .provideSome[Scope](ZLayer.succeed(systemTwo))

        oneMetric <- oneTimings.get
        twoMetric <- twoTimings.get

        twoOutcomes = twoResults.map(_._1)
        twoAttempts = twoResults.map(_._2)

        _ <- ZIO.succeed(Report.perDocument(oneResults, twoOutcomes))
        _ <- ZIO.succeed(Report.speed(oneResults, twoOutcomes, twoAttempts, oneMetric, twoMetric))
        _ <- ZIO.succeed(Report.cost(oneResults, twoOutcomes))
        _ <- ZIO.succeed(Report.summary(oneResults, twoOutcomes))
        _ <- ZIO.succeed(Report.conclusion(oneResults, twoOutcomes, twoAttempts))
      yield ()

  /** The name of the System One model, for the report header. */
  private def systemOneModelName: String =
    env("DECISION_MODEL").getOrElse("kev-latest")

  /** The name of the System Two model, for the report header. */
  private def systemTwoModelName: String =
    env("OLLAMA_MODEL").getOrElse("llama3.2:3b")

  /**
   * The HTTP client.
   *
   * The default timeouts are 30 seconds, which a local LLM on CPU can blow
   * through: a three-question request to llama3.2 takes 20-60 seconds on a
   * laptop. The timeouts are raised so a slow-but-working model is not
   * reported as a failure.
   */
  private val clientLayer: ZLayer[Any, Throwable, Client] =
    ZLayer.succeed(
      ZClient.Config.default.copy(
        connectionTimeout = Some(java.time.Duration.ofMinutes(5)),
        bodyReadTimeout = Some(java.time.Duration.ofMinutes(5)),
      )
    ) >>> ZClient.fromConfig

  /**
   * The System One model: Kev, self-hosted, over the System One protocol.
   *
   * The endpoint and model come from the environment, the same way the other
   * examples take them.
   */
  private def systemOneModel(
    client:  Client,
    timings: Ref[Option[MeasuredTypeSafe.Timings]],
  ): ZIO[Scope, Nothing, DecisionModel] =
    val endpoint = env("DECISION_ENDPOINT").getOrElse("http://127.0.0.1:8009")
    val model    = env("DECISION_MODEL").getOrElse("kev-latest")
    val apiKey   = env("DECISION_API_KEY").getOrElse("local")

    val url = decode(endpoint).fold(
      e => throw new IllegalArgumentException(s"bad DECISION_ENDPOINT '$endpoint': $e"),
      identity,
    )

    ZIO.scoped(
      MeasuredTypeSafe
        .layer(TypeSafe.ApiKey(apiKey), ModelId(model), url, timings)
        .build
        .map(_.get[DecisionModel])
        .provideSome[Scope](ZLayer.succeed(client))
    )

  /**
   * The System Two model: a general-purpose LLM served by Ollama.
   *
   * `ollama pull llama3.2:3b` gets the model; Ollama serves it on
   * `127.0.0.1:11434` by default.
   */
  private def systemTwoModel(
    client:  Client,
    timings: Ref[Option[Ollama.Timings]],
  ): ZIO[Scope, Nothing, DecisionModel] =
    val endpoint = env("OLLAMA_ENDPOINT").getOrElse("http://127.0.0.1:11434")
    val model    = env("OLLAMA_MODEL").getOrElse("llama3.2:3b")

    val url = decode(endpoint).fold(
      e => throw new IllegalArgumentException(s"bad OLLAMA_ENDPOINT '$endpoint': $e"),
      identity,
    )

    ZIO.scoped(
      Ollama
        .layer(Ollama.ApiKey(env("OLLAMA_API_KEY").getOrElse("ollama")), ModelId(model), url, timings)
        .build
        .map(_.get[DecisionModel])
        .provideSome[Scope](ZLayer.succeed(client))
    )

  /** A trimmed, non-empty setting, if it is set. */
  private def env(name: String): Option[String] =
    Option(java.lang.System.getProperty(name))
      .orElse(sys.env.get(name))
      .map(_.trim)
      .filter(_.nonEmpty)

  /** Decodes a URL, failing loudly on a bad one. */
  private def decode(url: String): Either[String, zio.http.URL] =
    zio.http.URL.decode(url).left.map(_.getMessage)
