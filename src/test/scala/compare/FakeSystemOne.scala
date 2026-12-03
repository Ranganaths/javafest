package compare

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import zio.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8

/**
 * A stand-in for the System One endpoint, so the comparison's tests need no
 * network, no API key and no GPU.
 *
 * It answers with a proper distribution over the options, which is what a
 * System One model does — that is the property the comparison's calibration
 * check looks at.
 */
object FakeSystemOne:

  /** The canned response. */
  val response: String =
    """{
      "model": "jev-latest",
      "answers": {
        "documentType": {
          "type": "choice",
          "choice": "invoice",
          "confidence": 0.94,
          "probabilities": { "invoice": 0.94, "contract": 0.02, "report": 0.02, "receipt": 0.01, "other": 0.01 }
        },
        "urgency": {
          "type": "score",
          "score": 0.0,
          "confidence": 1.0,
          "legend": { "0": "Routine", "1": "Notable", "2": "Critical" },
          "probabilities": { "0": 1.0, "1": 0.0, "2": 0.0 }
        },
        "needsHuman": {
          "type": "noul",
          "noul": 0.05
        }
      },
      "usage": { "input_tokens": 400, "output_tokens": 12 }
    }"""

  /**
   * Starts the fake on a random free port.
   *
   * @return the base URL and a handle that stops the server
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

  /** Writes the response and closes the exchange. */
  private def respond(exchange: HttpExchange): Unit =
    val bytes = response.getBytes(UTF_8)
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(200, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()
