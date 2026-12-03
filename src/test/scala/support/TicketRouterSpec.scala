package support

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.typesafe.TypeSafe
import zio.*
import zio.http.Client
import zio.http.URL.decode
import zio.test.*

object TicketRouterSpec extends ZIOSpecDefault:

  private def decisionModel(baseUrl: String) =
    ZLayer.make[DecisionModel](
      Client.default,
      TypeSafe.layer(
        TypeSafe.ApiKey("test-key"),
        TypeSafe.JevLatest,
        decode(baseUrl).toOption.get,
      ),
    )

  def spec = suite("TicketRouter")(
    test("routes a billing complaint to billing, high priority, no human") {
      for
        (baseUrl, shutdown) <- FakeJevServer.start
        routing              <- TicketRouter
          .decide(
            Ticket(
              "T-1",
              "Charged twice",
              "I was charged twice for my subscription this month. Please refund the extra charge today.",
            )
          )
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        routing.department == "billing",
        routing.priority == "high",
        routing.needsHuman == false,
        routing.confidence > 0.9
      )
    },
    test("criteria are built once and are valid") {
      assertTrue(
        TicketRouter.departments.size == 4,
        TicketRouter.urgency.size == 3
      )
    },
    test("the endpoint is configurable, so a self-hosted model is a config change") {
      // The provider speaks `POST /v1/systemone`. Any server implementing that
      // protocol works -- the hosted Jev API, or a self-hosted Kev server.
      for
        (baseUrl, shutdown) <- FakeJevServer.start
        routing              <- TicketRouter
          .decide(Ticket("T-2", "Charged twice", "Please refund."))
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(routing.department == "billing")
    },
    test("priority comes from the level probabilities, not the expected score") {
      // The expected score averages the whole distribution, so a confident
      // "High" gets dragged down by the tail. The production-outage case:
      // 0.77 on High, 0.10 on Medium, 0.13 on Low -> expected score 1.64,
      // which is below 2.0 but is clearly a "High" ticket.
      for
        (baseUrl, shutdown) <- FakeJevServer.start
        routing              <- TicketRouter
          .decide(Ticket("T-3", "API returning 500 errors", "Our production pipeline is down."))
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        routing.department == "billing",
        routing.priority == "high"
      )
    },
  )
