package docs.pdf

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import zio.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8

/**
 * A stand-in for the Jev endpoint that answers with the document-triage
 * questions, so the tests need no network, no API key and no GPU.
 *
 * The response follows the same JSON shape the real `POST /v1/systemone`
 * returns, and it is chosen per test so the routing logic can be checked
 * against a known distribution rather than a happy-path one.
 */
object FakeJevServer:

  /**
   * Starts the fake on a random free port.
   *
   * @param response the JSON body to answer every request with
   * @return the base URL and a handle that stops the server
   */
  def start(response: String): UIO[(String, UIO[Unit])] =
    ZIO.succeed {
      val server = HttpServer.create()
      server.bind(new InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext("/v1/systemone", (ex: HttpExchange) => respond(ex, response))
      server.start()
      val port = server.getAddress.getPort
      (s"http://127.0.0.1:$port", ZIO.succeed(server.stop(0)))
    }

  /** Starts the fake with the default document-triage response. */
  def start(): UIO[(String, UIO[Unit])] = start(defaultResponse)

  /**
   * The default response: a contract whose urgency the model puts 0.77 on
   * "Critical" and 0.23 on the levels below.
   *
   * This is the shape that makes the point. The expected score is 1.64 —
   * under 2.0 — so a threshold on the score calls it "medium" and a
   * threshold on the level probabilities calls it "high". The distribution
   * is what the model actually believes; the mean smooths it away.
   */
  val defaultResponse: String =
    """{
      "model": "jev-latest",
      "answers": {
        "documentType": {
          "type": "choice",
          "choice": "contract",
          "confidence": 0.88,
          "probabilities": { "invoice": 0.03, "contract": 0.88, "report": 0.04, "receipt": 0.02, "other": 0.03 }
        },
        "urgency": {
          "type": "score",
          "score": 1.6368,
          "confidence": 0.41,
          "legend": { "0": "Routine", "1": "Notable", "2": "Critical" },
          "probabilities": { "0": 0.1297, "1": 0.1039, "2": 0.7665 }
        },
        "needsHuman": {
          "type": "noul",
          "noul": 0.81
        }
      },
      "usage": { "input_tokens": 900, "output_tokens": 24 }
    }"""

  /**
   * A response for a routine document: confident, low urgency, no escalation.
   */
  val routineResponse: String =
    """{
      "model": "jev-latest",
      "answers": {
        "documentType": {
          "type": "choice",
          "choice": "invoice",
          "confidence": 0.96,
          "probabilities": { "invoice": 0.96, "contract": 0.01, "report": 0.01, "receipt": 0.01, "other": 0.01 }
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
          "noul": 0.04
        }
      },
      "usage": { "input_tokens": 700, "output_tokens": 20 }
    }"""

  /** Writes the response and closes the exchange. */
  private def respond(exchange: HttpExchange, response: String): Unit =
    val bytes = response.getBytes(UTF_8)
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(200, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()
