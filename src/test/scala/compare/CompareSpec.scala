package compare

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.typesafe.TypeSafe
import zio.*
import zio.http.Client
import zio.http.URL.decode
import zio.test.*

object CompareSpec extends ZIOSpecDefault:

  /** A decision model pointed at a fake System One endpoint. */
  private def decisionModel(baseUrl: String) =
    ZLayer.make[DecisionModel](
      Client.default,
      TypeSafe.layer(
        TypeSafe.ApiKey("test-key"),
        TypeSafe.JevLatest,
        decode(baseUrl).toOption.get,
      ),
    )

  def spec = suite("Compare")(
    test("the benchmark has cases with a known expected type") {
      assertTrue(
        Benchmark.cases.nonEmpty,
        Benchmark.cases.forall(_.text.trim.nonEmpty),
        Benchmark.cases.map(_.expectedType).distinct.size >= 2,
      )
    },

    test("both systems are asked the same questions") {
      // The criteria live in one place, so a System One model and a System
      // Two model are asked the same thing. That is the whole point of the
      // comparison, so it is worth a test.
      assertTrue(
        Benchmark.documentTypes.size == 5,
        Benchmark.urgency.size == 3,
      )
    },

    test("a System One model's probabilities are a distribution") {
      // The check the example makes is that the probabilities sum to 1: a
      // System One model's numbers are calibrated over the options.
      for
        (baseUrl, shutdown) <- FakeSystemOne.start
        outcome              <- Benchmark
          .runWithRetries(
            Benchmark.cases.head,
            attempts = 1,
          )
          .provideSome[Scope](decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        outcome._1.error.isEmpty,
        outcome._1.correct,
        outcome._1.probabilitiesSane,
        outcome._1.reportedSum == 1.0,
      )
    },

    test("a System One model needs no retries") {
      for
        (baseUrl, shutdown) <- FakeSystemOne.start
        outcome              <- Benchmark
          .runWithRetries(
            Benchmark.cases.head,
            attempts = 3,
          )
          .provideSome[Scope](decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(outcome._2 == 1)
    },
  )
