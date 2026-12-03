package compare

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.typesafe.TypeSafe
import com.jamesward.zio_decisions.ollama.Ollama
import zio.*
import zio.http.{Client, ZClient}
import zio.http.URL.decode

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
 * | `POST /v1/systemone` | `POST /v1/chat/completions` with a JSON schema |
 * | calibrated probabilities | a point estimate and self-reported numbers |
 */
object CompareMain extends ZIOAppDefault:

  override def run: ZIO[Any, Throwable, Unit] =
    program
      .provide(
        ZLayer.make[Client](clientLayer),
      )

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
  /** The comparison itself. */
  val program: ZIO[Client, Nothing, Unit] =
    ZIO.scoped:
      for
        client <- ZIO.service[Client]
        _      <- ZIO.succeed {
          println("Running the benchmark against both systems...")
          println("")
        }
        systemOne <- systemOneModel(client)
        systemTwo <- systemTwoModel(client)

        _ <- ZIO.succeed(header())
        oneResults <- Benchmark.runAll.provideSome[Scope](ZLayer.succeed(systemOne))
        twoResults <- ZIO
          .foreach(Benchmark.cases)(Benchmark.runWithRetries(_))
          .provideSome[Scope](ZLayer.succeed(systemTwo))

        _ <- ZIO.succeed(println(""))
        _ <- ZIO.succeed(summary(oneResults, twoResults.map(_._1)))
        _ <- ZIO.succeed(retries(twoResults.map(_._2)))
      yield ()

  /** Prints the column header. */
  private def header(): Unit =
    println(f"${"document"}%-34s ${"System One (Kev)"}%-26s ${"System Two (llama3.2)"}%-26s")
    println("-" * 86)

  /**
   * Prints the comparison table and the summary.
   *
   * @param one the System One results
   * @param two the System Two results
   */
  private def summary(one: List[Benchmark.Outcome], two: List[Benchmark.Outcome]): Unit =
    one.zip(two).foreach: (a, b) =>
      val mark = if a.correct then "ok" else "XX"
      println(f"${a.label}%-34s")
      println(f"  System One: $mark%2s  type=${a.documentType}%-10s urgency=${a.urgency}%-8s escalate=${a.escalateProbability}%.2f  probs=${a.reportedSum}%.2f  ${a.latencyMs}%5d ms")
      println(f"  System Two: ${if b.correct then "ok" else "XX"}%2s  type=${b.documentType}%-10s urgency=${b.urgency}%-8s escalate=${b.escalateProbability}%.2f  probs=${b.reportedSum}%.2f  ${b.latencyMs}%5d ms")
      a.error.foreach(e => println(s"  System One error: $e"))
      b.error.foreach(e => println(s"  System Two error: $e"))

    println()
    println("summary")
    println("-------")
    println(f"  type correct          System One ${one.count(_.correct)}/${one.size}   System Two ${two.count(_.correct)}/${two.size}")
    println(f"  probabilities sum to 1  System One ${one.count(_.probabilitiesSane)}/${one.size}   System Two ${two.count(_.probabilitiesSane)}/${two.size}")
    println(f"  total latency         System One ${one.map(_.latencyMs).sum}%6d ms   System Two ${two.map(_.latencyMs).sum}%6d ms")
    println()
    println("  'probabilities sum to 1' is the calibration check: a System One model's")
    println("  probabilities are a distribution over the options, so they must sum to 1.")
    println("  A System Two model is asked for the same numbers, but they are its own")
    println("  guess and need not add up to anything.")

  /**
   * Prints how many attempts the System Two model needed.
   *
   * A System One model answers in the shape the protocol requires on the
   * first try. A general-purpose model sometimes answers with malformed
   * JSON or a missing field, and has to be asked again. How often that
   * happens is part of the comparison.
   */
  private def retries(attempts: List[Int]): Unit =
    val extra = attempts.count(_ > 1)
    println()
    println(f"  System Two needed a retry on $extra%2d of ${attempts.size} documents")
    if extra > 0 then
      println("  (a retry means the answer could not be decoded at all, not that it was wrong)")

  /**
   * The System One model: Kev, self-hosted, over the System One protocol.
   *
   * The endpoint and model come from the environment, the same way the other
   * examples take them.
   */
  private def systemOneModel(client: Client): ZIO[Scope, Nothing, DecisionModel] =
    val endpoint = env("DECISION_ENDPOINT").getOrElse("http://127.0.0.1:8009")
    val model    = env("DECISION_MODEL").getOrElse("kev-latest")
    val apiKey   = env("DECISION_API_KEY").getOrElse("local")

    val url = decode(endpoint).fold(
      e => throw new IllegalArgumentException(s"bad DECISION_ENDPOINT '$endpoint': $e"),
      identity,
    )

    TypeSafe
      .layer(TypeSafe.ApiKey(apiKey), ModelId(model), url)
      .build
      .map(_.get[DecisionModel])
      .provideSome[Scope](ZLayer.succeed(client))

  /**
   * The System Two model: a general-purpose LLM served by Ollama.
   *
   * `ollama pull llama3.2:3b` gets the model; Ollama serves it on
   * `127.0.0.1:11434` by default.
   */
  private def systemTwoModel(client: Client): ZIO[Scope, Nothing, DecisionModel] =
    val endpoint = env("OLLAMA_ENDPOINT").getOrElse("http://127.0.0.1:11434")
    val model    = env("OLLAMA_MODEL").getOrElse("llama3.2:3b")

    val url = decode(endpoint).fold(
      e => throw new IllegalArgumentException(s"bad OLLAMA_ENDPOINT '$endpoint': $e"),
      identity,
    )

    Ollama
      .layer(Ollama.ApiKey(env("OLLAMA_API_KEY").getOrElse("ollama")), ModelId(model), url)
      .build
      .map(_.get[DecisionModel])
      .provideSome[Scope](ZLayer.succeed(client))

  /** A trimmed, non-empty setting, if it is set. */
  private def env(name: String): Option[String] =
    Option(java.lang.System.getProperty(name))
      .orElse(sys.env.get(name))
      .map(_.trim)
      .filter(_.nonEmpty)
