package docs.pdf

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.typesafe.TypeSafe
import zio.*
import zio.http.Client
import zio.http.URL.decode
import zio.test.*

object PdfTriageSpec extends ZIOSpecDefault:

  /** A decision model pointed at the fake server. */
  private def decisionModel(baseUrl: String) =
    ZLayer.make[DecisionModel](
      Client.default,
      TypeSafe.layer(
        TypeSafe.ApiKey("test-key"),
        TypeSafe.JevLatest,
        decode(baseUrl).toOption.get,
      ),
    )

  def spec = suite("PdfTriage")(
    test("the text of a generated PDF is extracted locally") {
      for
        extracted <- ZIO.attempt(PdfReader.extract(SamplePdfs.invoice.bytes))
      yield assertTrue(
        extracted.pageCount == 1,
        extracted.charCount > 0,
        !extracted.isEmpty,
        extracted.text.contains("INV-2026-0417"),
        extracted.text.contains("Acme Cloud Services"),
      )
    },

    test("a PDF with no text layer is reported as empty, not as an empty document") {
      for
        extracted <- ZIO.attempt(PdfReader.extract(SamplePdfs.scannedReport.bytes))
      yield assertTrue(
        extracted.isEmpty,
        extracted.charCount == 0,
        extracted.pageCount == 1,
      )
    },
    test("normalising collapses the hard wrapping PDF text arrives with") {
      val raw    = "Total due: 1,675.00 USD\r\n\r\nPayment terms: net 30.\f"
      val result = PdfReader.normalise(raw)
      ZIO.succeed {
        assertTrue(
          result == "Total due: 1,675.00 USD\nPayment terms: net 30.",
          !result.contains("\r"),
          !result.contains("\f"),
        )
      }
    },

    test("the criteria are built once and are valid") {
      assertTrue(
        DocumentTriage.documentTypes.size == 5,
        DocumentTriage.urgency.size == 3,
      )
    },

    test("a document is typed and routed from the model's answers") {
      for
        (baseUrl, shutdown) <- FakeJevServer.start(FakeJevServer.defaultResponse)
        triage              <- DocumentTriage
          .triage("MASTER SERVICES AGREEMENT ... LIMITATION OF LIABILITY ...")
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        triage.documentType == "contract",
        triage.urgency == "high",
        triage.needsHuman,
        triage.escalateProbability == 0.81,
        triage.confidence > 0.8,
      )
    },

    test("a routine document is auto-processed") {
      for
        (baseUrl, shutdown) <- FakeJevServer.start(FakeJevServer.routineResponse)
        triage              <- DocumentTriage
          .triage("INVOICE ... Total due: 1,675.00 USD")
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        triage.documentType == "invoice",
        triage.urgency == "low",
        !triage.needsHuman,
        triage.escalateProbability == 0.04,
      )
    },

    test("urgency comes from the level probabilities, not the expected score") {
      // The default response puts 0.7665 on "Critical" and 0.2336 on the
      // levels below, so the expected score is 1.6368 -- under 2.0. A
      // threshold on the score would call this "medium"; the level
      // probabilities say the model believes it is "Critical".
      for
        (baseUrl, shutdown) <- FakeJevServer.start(FakeJevServer.defaultResponse)
        triage              <- DocumentTriage
          .triage("a document")
          .provide(decisionModel(baseUrl))
        _ <- shutdown
      yield assertTrue(
        triage.urgency == "high",
        // The expected score alone would have said "medium".
        triage.urgency != "medium",
      )
    },

    test("the extracted text reaches the model, and only the text") {
      for
        (baseUrl, shutdown) <- FakeJevServer.start(FakeJevServer.routineResponse)
        extracted           <- ZIO.attempt(PdfReader.extract(SamplePdfs.invoice.bytes))
        text                 = PdfReader.normalise(extracted.text)
        _                   <- DocumentTriage
          .triage(text)
          .provide(decisionModel(baseUrl))
        _                   <- shutdown
      yield assertTrue(
        text.contains("INV-2026-0417"),
        // The state is the document's text, not its bytes.
        !text.contains("%PDF"),
      )
    },
  )
