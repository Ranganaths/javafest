package docs.pdf

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper

import java.nio.file.Path
import scala.jdk.CollectionConverters.*

/**
 * Reads the text out of a PDF, locally.
 *
 * The decision model does not read PDFs. Jev takes *text* as its state, so
 * the bytes never leave the machine: PDFBox pulls the text out of the file
 * here, and only that text is sent over the wire.
 *
 * That split matters for two reasons:
 *
 *   - **Privacy.** The PDF may hold data you would never want to upload to
 *     a hosted API. Extracting locally means the model only ever sees the
 *     text you chose to send.
 *   - **Cost.** The hosted API charges per *input token*. A PDF's text is
 *     usually a fraction of its file size, so extracting first is what
 *     keeps the bill proportional to the document's length rather than to
 *     how it was encoded.
 *
 * A PDF with no text layer (a pure scan) yields no text here. That case is
 * not silently treated as an empty document: [[extract]] reports it, so the
 * caller can route it to OCR instead of asking a question about nothing.
 */
object PdfReader:

  /** The text of a PDF, plus what we learned while getting it. */
  final case class Extracted(
    text:       String,
    pageCount:  Int,
    /** True when the PDF carried no extractable text (a scan, say). */
    isEmpty:    Boolean,
    /** Non-whitespace characters of text the file actually held. */
    charCount:  Int,
  )

  /** Builds an [[Extracted]] from raw PDF text. */
  private def extracted(doc: PDDocument, text: String): Extracted =
    Extracted(
      text      = text,
      pageCount = doc.getNumberOfPages,
      isEmpty   = text.trim.isEmpty,
      // Count the characters that carry content. A page with no text layer
      // still yields a form feed or a newline from the stripper, and
      // reporting "1 character" for an empty page would be a lie.
      charCount = text.count(!_.isWhitespace),
    )

  /**
   * Extracts the text of every page, in page order.
   *
   * @param path the PDF to read
   * @return the extracted text and its metadata
   */
  def extract(path: Path): Extracted =
    using(Loader.loadPDF(path.toFile)): doc =>
      val stripper = new PDFTextStripper()
      extracted(doc, stripper.getText(doc))

  /**
   * Extracts the text of a PDF held in memory.
   *
   * @param bytes the raw PDF bytes
   * @return the extracted text and its metadata
   */
  def extract(bytes: Array[Byte]): Extracted =
    using(Loader.loadPDF(bytes)): doc =>
      val stripper = new PDFTextStripper()
      extracted(doc, stripper.getText(doc))

  /**
   * Extracts only the first `pages` pages.
   *
   * Useful for a document whose first page is a summary and whose back pages
   * are appendices nobody needs to read. Cheaper, and it keeps the state
   * within the model's context window.
   */
  def extract(path: Path, pages: Int): Extracted =
    using(Loader.loadPDF(path.toFile)): doc =>
      val stripper = new PDFTextStripper()
      stripper.setStartPage(1)
      stripper.setEndPage(math.min(pages, doc.getNumberOfPages))
      extracted(doc, stripper.getText(doc))

  /** Closes the document when the block is done. */
  private def using[A](doc: PDDocument)(f: PDDocument => A): A =
    try f(doc)
    finally doc.close()

  /**
   * Normalises extracted PDF text into the shape a model reads best.
   *
   * PDF text arrives as it was laid out on the page: hard-wrapped lines, runs
   * of spaces used for column alignment, and a form feed at the end of every
   * page. Left alone, that noise dilutes the model's attention over the
   * actual sentences. This collapses the wrapping, tidies the spacing, and
   * drops the form feeds, so the state reads like the document.
   *
   * Page boundaries are *not* marked. If your questions care about which page
   * something is on, keep the form feeds and say so in the instructions.
   */
  def normalise(raw: String): String =
    raw
      .replace("\r\n", "\n")
      .replace('\f', '\n')
      .split("\n")
      .toList
      .map(_.replaceAll("[ \\t]+", " ").trim)
      .filter(_.nonEmpty)
      .mkString("\n")

  /** The lines of a normalised document, for a quick look in a test. */
  def lines(text: String): List[String] =
    text.linesIterator.map(_.trim).filter(_.nonEmpty).toList
