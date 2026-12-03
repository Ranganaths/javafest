package support

import com.jamesward.zio_decisions.DecisionModel
import zio.*
import zio.http.Client

object Main extends ZIOAppDefault:

  override def run: ZIO[Any, Throwable, Unit] =
    TicketRouter.program
      .mapError(_.asInstanceOf[Throwable])
      .provide(
        ZLayer.make[DecisionModel](
          Client.default,
          DecisionEndpoint.live,
        )
      )
