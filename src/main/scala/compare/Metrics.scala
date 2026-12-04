package compare

/**
 * The per-document measurements the report shows.
 *
 * The backends' own numbers -- their server-side latency, their load and
 * prefill times, how many tokens the decode produced -- are published by
 * the providers themselves, because the library's `Result` carries only
 * the token counts.
 *
 * These are the client-side measurements, kept per document so the report
 * can show a mean and a median.
 *
 * @param clientLatencyMs the wall-clock time the client saw
 * @param inputTokens     tokens read
 * @param outputTokens    tokens produced
 */
final case class Metrics(
  clientLatencyMs: Long,
  inputTokens:     Int,
  outputTokens:    Int,
)
