package support

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import zio.*

import java.net.InetSocketAddress

/**
 * A tiny stand-in for the Jev endpoint, used by the tests so they can run
 * without a network or an API key. It answers with the same JSON shape the
 * real `POST /v1/systemone` returns.
 */
object FakeJevServer:

  /** The canned response for the support-triage questions. */
  val response: String =
    """{
      "model": "jev-latest",
      "answers": {
        "department": {
          "type": "choice",
          "choice": "billing",
          "confidence": 0.91,
          "probabilities": { "billing": 0.91, "technical": 0.05, "account": 0.02, "sales": 0.02 }
        },
        "urgency": {
          "type": "score",
          "score": 2.0,
          "confidence": 0.88,
          "legend": { "0": "Low", "1": "Medium", "2": "High" },
          "probabilities": { "0": 0.02, "1": 0.08, "2": 0.90 }
        },
        "needsHuman": {
          "type": "noul",
          "noul": 0.12
        }
      },
      "usage": { "input_tokens": 120, "output_tokens": 12 }
    }"""

  private def respond(exchange: HttpExchange): Unit =
    val bytes = response.getBytes("UTF-8")
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(200, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()

  /** Starts the fake on a random free port.
   * Returns the base URL and a handle that stops the server.
   */
  def start: UIO[(String, UIO[Unit])] =
    ZIO.succeed {
      val server = HttpServer.create()
      server.bind(new InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext("/v1/systemone", (ex: HttpExchange) => respond(ex))
      server.start()
      val port = server.getAddress.getPort
      (s"http://127.0.0.1:$port", ZIO.succeed(server.stop(0)))
    }
