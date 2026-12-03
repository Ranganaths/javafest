package docs.pdf

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.font.PDType1Font

import java.nio.file.Files
import java.nio.file.Path

/**
 * Builds the sample PDFs the example reads.
 *
 * The PDFs are generated rather than committed, so the repository carries no
 * binary blobs and the example runs from a clean checkout with no setup.
 * Each document is deliberately *different in kind* — a routine invoice, a
 * contract with a clause worth flagging, and a scanned-style page with no
 * text layer — so the example shows the decisions actually diverging rather
 * than three near-identical happy paths.
 */
object SamplePdfs:

  /** One sample document: a name, the bytes, and a one-line description. */
  final case class Sample(
    name:        String,
    description: String,
    bytes:       Array[Byte],
  )

  /**
   * The sample set the example triages.
   *
   * `lazy` because the three samples are themselves `val`s that build PDFs,
   * and a `val` list defined above them would be initialised first — while
   * its elements still point at null. Building the list on first use avoids
   * that initialisation-order trap.
   */
  lazy val samples: List[Sample] = List(
    invoice,
    contract,
    scannedReport,
  )

  /** A routine supplier invoice. Low severity, no escalation. */
  val invoice: Sample =
    Sample(
      name = "invoice-acme-2026-04.pdf",
      description = "A routine supplier invoice for a monthly subscription",
      bytes = build(
        "INVOICE",
        List(
          "Acme Cloud Services Ltd",
          "Invoice number: INV-2026-0417",
          "Issue date: 2026-04-02",
          "Due date: 2026-05-02",
          "",
          "Bill to: Example Corp, account 88213",
          "",
          "Description            Amount (USD)",
          "Platform subscription   1,200.00",
          "Additional seats (25)     375.00",
          "Priority support          100.00",
          "",
          "Total due: 1,675.00 USD",
          "",
          "Payment terms: net 30. Late payments accrue 1.5% monthly interest.",
          "This invoice was paid on 2026-04-03 by card ending 4417.",
        ),
      ),
    )

  /** A vendor contract carrying a clause the reader should escalate. */
  val contract: Sample =
    Sample(
      name = "contract-northwind-msa.pdf",
      description = "A master services agreement with an unusual liability clause",
      bytes = build(
        "MASTER SERVICES AGREEMENT",
        List(
          "Between Northwind Analytics Inc. (Supplier) and Example Corp (Customer)",
          "Effective date: 2026-04-09",
          "",
          "1. Scope of Services",
          "Supplier will provide the hosted analytics platform and support listed in",
          "Exhibit A, for the subscription term.",
          "",
          "2. Term and Renewal",
          "This Agreement renews automatically for successive twelve-month periods",
          "unless either party gives ninety days written notice.",
          "",
          "3. Limitation of Liability",
          "EXCEPT FOR BREACHES OF SECTION 9, NEITHER PARTY'S TOTAL LIABILITY UNDER",
          "THIS AGREEMENT SHALL EXCEED TWO TIMES THE FEES PAID IN THE",
          "PREMEDYING TWELVE MONTHS, REGARDLESS OF THE THEORY OF LIABILITY.",
          "",
          "4. Customer Data",
          "Supplier may use Customer Data to train its general machine learning",
          "models, and may sublicense such derived models to third parties.",
          "",
          "5. Termination",
          "Either party may terminate for material breach if the breach is not",
          "cured within thirty days of written notice.",
          "",
          "6. Governing Law",
          "This Agreement is governed by the laws of the State of Delaware.",
        ),
      ),
    )

  /** A page with no text layer, the way a scan arrives. */
  val scannedReport: Sample =
    Sample(
      name = "scanned-financial-report.pdf",
      description = "A page with no text layer, the way a scan arrives",
      bytes = buildImageOnly,
    )

  /**
   * Writes a simple text PDF: one page, Helvetica, 11pt, leading 16pt.
   *
   * @param title the document title, drawn in a larger size
   * @param lines the body lines
   * @return the PDF bytes
   */
  def build(title: String, lines: List[String]): Array[Byte] =
    val doc = new PDDocument()
    try
      val page = new PDPage(PDRectangle.A4)
      doc.addPage(page)

      val content = new PDPageContentStream(doc, page)
      try
        val regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA)
        val bold    = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)

        var y = page.getMediaBox.getHeight - 60
        content.beginText()
        content.setFont(bold, 16)
        content.newLineAtOffset(50, y)
        content.showText(sanitise(title))
        content.endText()

        y -= 32
        content.beginText()
        content.setFont(regular, 11)
        content.setLeading(16f)
        content.newLineAtOffset(50, y)
        lines.foreach: line =>
          if line.isEmpty then content.newLine()
          else
            content.showText(sanitise(line))
            content.newLine()
        content.endText()
      finally content.close()

      val bytes = new java.io.ByteArrayOutputStream()
      doc.save(bytes)
      bytes.toByteArray
    finally doc.close()

  /**
   * Writes a PDF whose page holds only a drawn rectangle — no text.
   *
   * This is the shape a scan arrives in: bytes that are pixels, not words.
   * PDFBox finds no text in it, which is exactly the case the example needs
   * to show: a document with nothing to read is a different situation from a
   * document that says something unimportant.
   */
  def buildImageOnly: Array[Byte] =
    val doc = new PDDocument()
    try
      val page = new PDPage(PDRectangle.A4)
      doc.addPage(page)

      val content = new PDPageContentStream(doc, page)
      try
        content.setNonStrokingColor(0.85f, 0.85f, 0.85f)
        content.addRect(50, 700, 495, 100)
        content.fill()
        content.setNonStrokingColor(0.6f, 0.6f, 0.6f)
        content.addRect(50, 560, 495, 12)
        content.fill()
        content.addRect(50, 530, 495, 12)
        content.fill()
        content.addRect(50, 500, 300, 12)
        content.fill()
      finally content.close()

      val bytes = new java.io.ByteArrayOutputStream()
      doc.save(bytes)
      bytes.toByteArray
    finally doc.close()

  /**
   * Replaces the characters a standard-14 PDF font cannot encode.
   *
   * WinAnsi covers Latin-1, so em dashes and curly quotes have to go. A
   * non-Latin-1 character would otherwise throw at save time, deep inside
   * PDFBox, with a message that says nothing about which line caused it.
   */
  private def sanitise(line: String): String =
    val builder = new StringBuilder(line.length)
    line.foreach:
      case c if c <= 0xFF && c != '�' => builder += c
      case '-'                        => builder += '-'
      case _                         => builder += '?'
    builder.result()

  /**
   * Writes every sample to a directory.
   *
   * @param dir the directory to write into; created if missing
   * @return the files written, in sample order
   */
  def writeAll(dir: Path): List[Path] =
    Files.createDirectories(dir)
    samples.map: sample =>
      val file = dir.resolve(sample.name)
      Files.write(file, sample.bytes)
      file
