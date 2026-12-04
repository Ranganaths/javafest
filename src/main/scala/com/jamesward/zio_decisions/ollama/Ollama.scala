package com.jamesward.zio_decisions.ollama

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.internal.Canonical
import zio.*
import zio.http.{Body, Client, Header, MediaType, URL}
import zio.json.*
import zio.json.ast.{Json, JsonCursor}

/**
 * A System Two model, served by Ollama, behind the same `DecisionModel`
 * interface as the System One model.
 *
 * ## Why this adapter exists
 *
 * `zio-decisions` ships two providers: `typesafe.TypeSafe` (the System One
 * protocol, `POST /v1/systemone`) and `openai.OpenAI` (OpenAI's Decisions
 * API, `POST /v1/decisions`). Ollama implements **neither**:
 *
 * {{{
 * POST http://127.0.0.1:11434/v1/decisions   -> 404
 * POST http://127.0.0.1:11434/v1/systemone   -> 404
 * POST http://127.0.0.1:11434/v1/chat/completions -> 200
 * }}}
 *
 * Ollama does implement OpenAI's *chat* API, and it supports
 * `response_format: json_schema` — a JSON Schema-constrained decode. That
 * is enough to make it answer the same typed questions, so this object
 * implements `DecisionModel` directly over the chat endpoint.
 *
 * The point of the example is the comparison, so the two systems are held
 * to the same interface: the same `ask` call, the same questions, the same
 * routing code. Only the provider differs.
 *
 * ## The structural difference, in one line
 *
 * | | System One (Kev / Jev) | System Two (llama3.2 via Ollama) |
 * |---|---|---|
 * | What it emits | calibrated probabilities | one option, plus self-reported probabilities |
 * | What you get | a distribution over every option | a point estimate with no distribution |
 * | What the numbers mean | calibrated against outcomes | the model's own guess, uncalibrated |
 *
 * A System One model answers "how likely is each option" and the numbers
 * mean something. A System Two model is asked the same questions and
 * reports its own confidence — which is *not* the same thing, and the
 * example measures the difference rather than asserting it.
 */
object Ollama:

  val Provider = "ollama"

  /** Ollama's default base URL. */
  val DefaultEndpoint: URL = URL.decode("http://127.0.0.1:11434").toOption.get

  /**
   * The measurements of one exchange.
   *
   * @param serverLatencyMs the model's own total, excluding HTTP overhead
   * @param loadMs          milliseconds loading the model into memory
   * @param prefillMs       milliseconds reading the prompt
   * @param decodeMs        milliseconds producing the answer
   * @param decodeTokens    tokens produced by the decode
   * @param inputTokens     tokens read
   * @param outputTokens    tokens produced
   * @param clientLatencyMs the wall-clock time the client saw
   */
  final case class Timings(
    serverLatencyMs: Double,
    loadMs:          Option[Double],
    prefillMs:       Option[Double],
    decodeMs:        Option[Double],
    decodeTokens:    Option[Int],
    inputTokens:     Int,
    outputTokens:    Int,
    clientLatencyMs: Long,
  )

  /**
   * The path Ollama's native chat API lives at.
   *
   * The native `/api/chat` endpoint is used rather than the
   * OpenAI-compatible `/v1/chat/completions` because it reports the
   * timings the comparison measures: `load_duration`, `prompt_eval_duration`
   * (the prefill) and `eval_duration` (the decode). The OpenAI-compatible
   * endpoint returns only the token counts.
   */
  val Path = "/api/chat"

  /** An API key. Ollama ignores it, but the OpenAI-compatible API wants one. */
  opaque type ApiKey = String
  object ApiKey:
    def apply(value: String): ApiKey = value
    extension (key: ApiKey) def unwrap: String = key

  /**
   * A System Two model served by Ollama, as a `DecisionModel`.
   *
   * @param apiKey   a token; Ollama ignores it
   * @param model    the Ollama model name, e.g. `llama3.2:3b`
   * @param client   the HTTP client
   * @param endpoint Ollama's base URL
   */
  final class Model(
    apiKey:   ApiKey,
    val defaultModel: ModelId,
    client:   Client,
    endpoint: URL,
    timings:  Ref[Option[Ollama.Timings]],
  ) extends DecisionModel:

    val provider: String = Provider

    private val authed: Client = client
      .url(endpoint)
      .addHeader(Header.Authorization.Bearer(apiKey: String))
      .addHeader(Header.ContentType(MediaType.application.json))

    def decide(request: DecisionModel.Request): IO[Decisions.Error, DecisionModel.Decision] =
      val model = request.model.getOrElse(defaultModel)

      // The schema the model is constrained to emit: one field per question,
      // each with the shape that question's answer needs.
      val schema = AnswerSchema.forQuestions(request.questions)
      val body = ChatRequest(
        model    = model.unwrap,
        messages = List(
          Message("system", SystemPrompt),
          Message("user", userPrompt(stateText(request.state), schema, request.questions)),
        ),
        format     = schema,
        stream     = false,
        // Temperature 0 makes the comparison reproducible. A general-purpose
        // model at Ollama's default temperature answers differently on every
        // run, which makes a two-column comparison meaningless.
        options = Some(RequestOptions(temperature = 0.0, topP = 1.0, seed = 0)),
      )

      val started = java.lang.System.nanoTime()
      for
        reply    <- ZIO.scoped(
          authed.post(Path)(Body.fromString(body.toJson)).flatMap(r => r.body.asString.map(r.status -> _))
        ).mapError(Decisions.Error.Transport.apply)
        elapsed   = (java.lang.System.nanoTime() - started) / 1000000
        response <- parse(reply._1, reply._2)
        answers  <- ZIO.foreach(request.questions) { case (id, q) =>
          ZIO.fromEither(answer(id, q, response.answers.get(id.unwrap))).map(id -> _)
        }
        _        <- timings.set(Some(response.timings(elapsed)))
      yield DecisionModel.Decision(
        answers.toMap,
        ModelId(response.modelName.getOrElse(model.unwrap)),
        Decisions.Usage(response.promptTokens, response.completionTokens),
      )

    /** Parses a chat-completions response into per-question answers. */
    private def parse(status: zio.http.Status, body: String): IO[Decisions.Error, ChatResponse] =
      if status.isSuccess then
        ZIO.fromEither(body.fromJson[ChatResponse]).mapError(e => Decisions.Error.Unexpected(status, s"Decode failed: $e"))
      else
        ZIO.fail(statusFailure(status, body))

    /** An HTTP status as the library's error, mapped the way its own providers map it. */
    private def statusFailure(status: zio.http.Status, body: String): Decisions.Error =
      status.code match
        case 400               => Decisions.Error.BadRequest(body)
        case 401               => Decisions.Error.Authentication(body)
        case 403               => Decisions.Error.PermissionDenied(body)
        case 404               => Decisions.Error.NotFound(body)
        case 422               => Decisions.Error.UnprocessableEntity(body)
        case 429               => Decisions.Error.RateLimit(body)
        case 529               => Decisions.Error.ServiceOverloaded(body)
        case s if s < 500      => Decisions.Error.Unexpected(status, body)
        case _                 => Decisions.Error.InternalServer(status, body)

    /**
     * One question's answer, decoded from the JSON the model emitted.
     *
     * A System Two model that returns an option outside the criteria, or a
     * probability outside `[0, 1]`, is a *malformed answer* — the same
     * failure a System One model would produce for a protocol violation.
     */
    private def answer(
      id:   QuestionId,
      q:    Question[?],
      raw:  Option[Json],
    ): Either[Decisions.Error, DynamicAnswer] =
      // The field helpers report a plain `String` problem; this turns one
      // into the library's `MalformedAnswer`, so a bad answer is a
      // protocol-shaped failure rather than a bare exception.
      def malformed(message: String): Either[Decisions.Error, DynamicAnswer] =
        Left(Decisions.Error.MalformedAnswer(id, message))

      def field[A](e: Either[String, A]): Either[Decisions.Error, A] =
        e.left.map(msg => Decisions.Error.MalformedAnswer(id, msg))

      raw match
        case None => malformed("no answer in the model's JSON")

        case Some(raw) =>
          val json = unwrapAnswer(raw)
          q match
            case n: Question.Noul[?] =>
              for
                p <- field(probabilityField(json, "noul").flatMap(validProbability))
              yield DynamicAnswer.Noul(p)

            case c: Question.Choice[?] =>
              for
                probs <- field(choiceProbabilities(json, c))
                choice <- field(resolveChoice(json, c, probs))
                conf  <- field(optionalProbability(json, "confidence"))
              yield DynamicAnswer.Choice(ChoiceAnswer(choice, probs, conf))

            case sc: Question.Score[?] =>
              for
                score  <- field(doubleField(json, "score"))
                probs  <- field(scoreProbabilities(json, sc))
                conf   <- field(optionalProbability(json, "confidence"))
                legend  = sc.criteria.levels.zipWithIndex.map((level, i) => i -> levelText(level)).toMap
              yield DynamicAnswer.Score(ScoreAnswer(score, legend, probs, conf))

            // `Question` has exactly three subtypes, all matched above, so
            // the only case left is null -- a question that was never built.
            case null => malformed("unsupported question type")

    /**
     * Unwraps a question's answer from the shape a general-purpose model
     * tends to produce.
     *
     * Asked for `{"documentType": {"choice": ..., "confidence": ...}}`,
     * llama3.2 often answers with the schema *template* filled in:
     *
     * {{{
     * "documentType": { "type": "object", "properties": { "choice": ..., ... } }
     * }}}
     *
     * It is echoing the shape it was given instead of filling it. The
     * values are all there, one level deeper, so the decoder looks for them
     * there rather than failing.
     */
    private def unwrapAnswer(answer: Json): Json =
      answer.get(JsonCursor.field("properties")) match
        case Right(inner) => inner
        case Left(_)      => answer

    private def probabilityField(json: Json, field: String): Either[String, Double] =
      json.get(JsonCursor.field(field)) match
        case Right(num: Json.Num) => Right(num.value.doubleValue)
        case Right(other)         => Left(s"'$field' is not a number: ${other.toJson}")
        case Left(problem)        => Left(s"no '$field' in the answer: $problem")

    private def doubleField(json: Json, field: String): Either[String, Double] =
      probabilityField(json, field)

    /**
     * A probability field that may be absent.
     *
     * `confidence` is the one field a general-purpose model sometimes
     * leaves out. A missing confidence is not a wrong answer: the choice
     * and its distribution are still there, and the code can fall back to
     * the distribution's own concentration. A confidence that is *present
     * but out of range* is a protocol violation, and still fails.
     */
    /**
     * A choice question's probabilities, filled in over every option.
     *
     * A model that answers `{"invoice": 0.9}` has picked `invoice` and said
     * it is fairly sure, but it has not said what it thinks of the other
     * options. The missing ones are zero: no probability mass was put on
     * them. The distribution is then complete over the criteria's options,
     * which is what the code compares against.
     */
    private def choiceProbabilities(json: Json, criteria: Question.Choice[?]): Either[String, Map[String, Probability]] =
      probabilityMapField(json, "probabilities").flatMap: reported =>
        val allowed = criteria.criteria.options.keys.toSet

        val extras = reported.keySet -- allowed
        if extras.nonEmpty then
          Left(s"probabilities mention options that are not in the criteria: ${extras.toList.sorted.mkString(", ")}")
        else
          val filled = allowed.map { option =>
            option -> reported.getOrElse(option, 0.0)
          }.toMap

          filled.foldLeft[Either[String, Map[String, Probability]]](Right(Map.empty)):
            case (acc, (k, p)) =>
              acc.flatMap: soFar =>
                validProbability(p).map(soFar.updated(k, _))

    /**
     * The option the model chose.
     *
     * Normally the model says which option it picked. Sometimes it does
     * not: it swaps `choice` and `probabilities`, putting the distribution
     * where the option name belongs, or omits `choice` altogether.
     *
     * The distribution still says which option won, so when the named
     * option is missing or is not one of the criteria's options, the
     * argmax of the distribution is used instead. A named option that is
     * *not* in the criteria is still an error: the model invented a
     * category, and silently accepting it would hide that.
     */
    private def resolveChoice(
      json:      Json,
      criteria:  Question.Choice[?],
      probs:     Map[String, Probability],
    ): Either[String, String] =
      val allowed = criteria.criteria.options.keys.toSet

      json.get(JsonCursor.field("choice")) match
        case Right(Json.Str(chosen)) if allowed.contains(chosen) => Right(chosen)
        case Right(Json.Str(chosen)) =>
          Left(s"'$chosen' is not one of the options: ${allowed.toList.sorted.mkString(", ")}")
        case Right(_) =>
          // The field is there but is not a string: the model put the
          // distribution there. Fall back to the argmax.
          argmax(probs, allowed)
        case Left(_) =>
          argmax(probs, allowed)

    /** The option with the highest probability. */
    private def argmax(probs: Map[String, Probability], allowed: Set[String]): Either[String, String] =
      probs.collect { case (k, p) if allowed.contains(k) => k -> p.unwrap }.toList match
        case Nil           => Left("no probabilities for any of the options")
        case (k, p) :: rest =>
          val best = rest.foldLeft((k, p)) { case ((bk, bp), (ck, cp)) => if cp > bp then (ck, cp) else (bk, bp) }
          Right(best._1)

    private def optionalProbability(json: Json, field: String): Either[String, Probability] =
      json.get(JsonCursor.field(field)) match
        case Right(num: Json.Num) => validProbability(num.value.doubleValue)
        case Right(other)          => Left(s"'$field' is not a number: ${other.toJson}")
        case Left(_)               => Probability(0.0)

    private def stringField(json: Json, field: String): Either[String, String] =
      json.get(JsonCursor.field(field)) match
        case Right(text: Json.Str) => Right(text.value)
        case Right(other)           => Left(s"'$field' is not a string: ${other.toJson}")
        case Left(problem)          => Left(s"no '$field' in the answer: $problem")

    private def probabilityMapField(json: Json, field: String): Either[String, Map[String, Double]] =
      json.get(JsonCursor.field(field)) match
        case Right(obj: Json.Obj) =>
          obj.fields.foldLeft[Either[String, Map[String, Double]]](Right(Map.empty)):
            case (acc, (k, num: Json.Num)) => acc.map(_.updated(k, num.value.doubleValue))
            case (acc, (_, other: Json))   => acc.left.map(_ => s"'$field' has a non-numeric entry: ${other.toJson}")
        case Right(other) => Left(s"'$field' is not an object: ${other.toJson}")
        case Left(problem) => Left(s"no '$field' in the answer: $problem")

    private def validProbability(p: Double): Either[String, Probability] =
      Probability(p).left.map(m => s"probability out of range: $p")

    private def validProbabilities(m: Map[String, Double]): Either[String, Map[String, Probability]] =
      m.foldLeft[Either[String, Map[String, Probability]]](Right(Map.empty)):
        case (acc, (k, p)) =>
          acc.flatMap: soFar =>
            validProbability(p).map(soFar.updated(k, _))

    /**
     * A score question's per-level probabilities, keyed by level index.
     *
     * The model emits the levels keyed by their index as a string, because
     * JSON object keys are strings. They come back as `Int` here, the way
     * the library keys a score's probabilities.
     */
    private def scoreProbabilities(json: Json, criteria: Question.Score[?]): Either[String, Map[Int, Probability]] =
      probabilityMapField(json, "probabilities").flatMap { m =>
        val levels = criteria.criteria.levels.indices.toSet

        val extras = m.keys.flatMap(_.toIntOption).toSet -- levels
        if extras.nonEmpty then
          Left(s"probabilities mention levels that are not in the criteria: ${extras.toList.sorted.mkString(", ")}")
        else
          val filled = levels.map { idx =>
            idx -> m.getOrElse(idx.toString, 0.0)
          }.toMap

          filled.foldLeft[Either[String, Map[Int, Probability]]](Right(Map.empty)):
            case (acc, (k, p)) =>
              acc.flatMap: soFar =>
                validProbability(p).map(soFar.updated(k, _))
      }

    /** A score level's description, as text. */
    private def levelText(level: Decisions.Content | Null): String =
      level match
        case null       => ""
        case c: Decisions.Content =>
          c.json match
            case Json.Str(s) => s
            case other        => other.toJson

    /** The state's text, as the model reads it. */
    private def stateText(state: Decisions.Content): String =
      state.json match
        case Json.Str(s) => s
        case other        => other.toJson

  /**
   * The Ollama model as a decision model, at an explicit endpoint.
   *
   * @param apiKey   a token; Ollama ignores it
   * @param model    the model name, e.g. `llama3.2:3b`
   * @param endpoint Ollama's base URL
   * @param timings  where the per-exchange timings are published
   */
  def layer(
    apiKey:   ApiKey,
    model:    ModelId,
    endpoint: URL = DefaultEndpoint,
    timings:  Ref[Option[Timings]],
  ): URLayer[Client, DecisionModel] =
    ZLayer.fromFunction((client: Client) => new Model(apiKey, model, client, endpoint, timings))

  // ---------- Wire format ----------

  /** A chat message. */
  final case class Message(role: String, content: String) derives JsonEncoder

  /** The OpenAI-compatible `response_format`. */
  final case class ResponseFormat(`type`: String, jsonSchema: JsonSchema) derives JsonEncoder

  /** A JSON Schema the model's output is constrained to. */
  final case class JsonSchema(name: String, schema: Json) derives JsonEncoder

  /**
   * An Ollama chat request, in the native `/api/chat` shape.
   *
   * The native endpoint takes `format` (the response format) and
   * `json_schema` at the top level, where the OpenAI-compatible endpoint
   * nests them under `response_format`.
   */
  final case class ChatRequest(
    model:           String,
    messages:        List[Message],
    /**
     * The response format: the JSON Schema itself.
     *
     * The native endpoint takes the schema inline. The OpenAI-compatible
     * endpoint instead takes `"format": "json_schema"` plus a separate
     * `json_schema` object.
     */
    format:          Json,
    stream:          Boolean,
    /** Sampling options; `None` leaves Ollama's defaults alone. */
    options:         Option[RequestOptions] = None,
  ) derives JsonEncoder

  /** Ollama's sampling options. */
  final case class RequestOptions(
    temperature: Double,
    topP:        Double = 1.0,
    seed:        Int = 0,
  ) derives JsonEncoder

  /** An OpenAI-compatible chat response, as far as this example needs it. */
  final case class ChatResponse(
    model:           Option[String] = None,
    choices:         List[Choice] = Nil,
    usage:           Option[TokenUsage] = None,
    /** The native endpoint's message, when it answered one. */
    message:         Option[MessageBody] = None,
    /** Nanoseconds spent loading the model into memory. */
    @jsonField("load_duration") loadDuration: Option[Long] = None,
    /** Nanoseconds spent reading the prompt -- the prefill. */
    @jsonField("prompt_eval_duration") promptEvalDuration: Option[Long] = None,
    /** Tokens read by the prefill. */
    @jsonField("prompt_eval_count") promptEvalCount: Option[Int] = None,
    /** Nanoseconds spent producing the answer -- the decode. */
    @jsonField("eval_duration") evalDuration: Option[Long] = None,
    /** Tokens produced by the decode. */
    @jsonField("eval_count") evalCount: Option[Int] = None,
    /** Nanoseconds for the whole request. */
    @jsonField("total_duration") totalDuration: Option[Long] = None,
  ) derives JsonDecoder:

    /** The message the model answered with. */
    def answeredMessage: Option[MessageBody] = message.orElse(choices.headOption.map(_.message))

    /** The first choice's message content, parsed as JSON. */
    def answerJson: Option[Json] =
      for
        msg    <- answeredMessage
        content <- msg.content
        parsed <- content.fromJson[Json].toOption
      yield parsed

    /**
     * The answers, keyed by question id.
     *
     * The model sometimes wraps its JSON in a markdown code fence, and
     * sometimes nests the answers under an `answers` key. Both are handled
     * here so the decoder sees the same shape either way.
     */
    def answers: Map[String, Json] =
      val root = answeredMessage
        .flatMap(_.content)
        .flatMap(content => parseContent(content))

      root.map { json =>
        // An `answers` wrapper, if the model added one.
        val unwrapped = json.get(JsonCursor.field("answers")) match
          case Right(inner) => inner
          case Left(_)      => json
        unwrapped match
          case obj: Json.Obj => obj.fields.toMap
          case _             => Map.empty[String, Json]
      }.getOrElse(Map.empty)


    /**
     * The model's message, parsed as JSON.
     *
     * A general-purpose model often answers with a markdown code fence even
     * when constrained to JSON, so the fence is stripped before parsing.
     */
    private def parseContent(content: String): Option[Json] =
      val trimmed = content.trim

      // A general-purpose model often answers with a markdown code fence,
      // and the fence is not always well-formed: the language tag may be
      // missing, the closing fence may be followed by a newline, and there
      // may be prose before it. Rather than strip the fence, take the JSON
      // itself: the first `{` to the last `}`.
      val candidate =
        val start = trimmed.indexOf('{')
        val end   = trimmed.lastIndexOf('}')
        if start >= 0 && end > start then trimmed.substring(start, end + 1)
        else trimmed

      candidate.fromJson[Json].toOption

    /** The model that answered. */
    def modelName: Option[String] = model

    /**
     * The measurements of this exchange.
     *
     * Ollama reports nanoseconds; they are converted to milliseconds here.
     *
     * @param clientLatencyMs the wall-clock time the client saw
     * @return the measurements
     */
    def timings(clientLatencyMs: Long): Ollama.Timings =
      def ms(nanos: Option[Long]): Option[Double] = nanos.map(_.toDouble / 1000000.0)

      Ollama.Timings(
        serverLatencyMs = ms(totalDuration).getOrElse(clientLatencyMs.toDouble),
        loadMs = ms(loadDuration),
        prefillMs = ms(promptEvalDuration),
        decodeMs = ms(evalDuration),
        decodeTokens = evalCount.map(_.toInt),
        inputTokens = promptTokens,
        outputTokens = completionTokens,
        clientLatencyMs = clientLatencyMs,
      )

    /**
     * The prompt tokens read.
     *
     * The native `/api/chat` endpoint reports `prompt_eval_count` at the
     * top level; the OpenAI-compatible endpoint reports it under `usage`.
     */
    def promptTokens: Int =
      promptEvalCount
        .orElse(usage.map(_.promptTokens))
        .getOrElse(0)

    /** The tokens produced by the decode. */
    def completionTokens: Int =
      evalCount
        .orElse(usage.map(_.completionTokens))
        .getOrElse(0)

  /** One choice in a chat response. */
  final case class Choice(message: MessageBody) derives JsonDecoder

  /** Nanoseconds -> milliseconds, for the durations Ollama reports. */
  def ms(nanos: Option[Long]): Option[Double] = nanos.map(_.toDouble / 1000000.0)

  /** A chat response message. */
  final case class MessageBody(role: String = "assistant", content: Option[String] = None) derives JsonDecoder

  /** Token usage. */
  final case class TokenUsage(promptTokens: Int = 0, completionTokens: Int = 0) derives JsonDecoder

  // ---------- Prompts ----------

  /**
   * The system prompt.
   *
   * It asks for probabilities, because the comparison is only meaningful if
   * the System Two model reports its own numbers. Whether those numbers are
   * *calibrated* is exactly what the example measures — the prompt does not
   * claim they are.
   *
   * The prompt is deliberately short. A longer one that explains every
   * field derails llama3.2 into asking a clarifying question instead of
   * answering, which is a fair measure of how a general-purpose model
   * handles the task.
   */
  val SystemPrompt: String =
    """You are a decision engine. You answer questions about a document.

You are GIVEN the questions. Do not ask for them. Answer all of them now, in one response.

For a choice question, "choice" is one of the listed options, and "probabilities" gives a number for every listed option.
For a score question, "score" is the level index starting at 0, and "probabilities" gives a number for every level.
For a noul question, "noul" is the probability that the answer is yes.
"confidence" is a number between 0 and 1. Every probability is between 0 and 1.

Respond with JSON only, matching the given schema. No prose, no code fence."""

  /**
   * The user prompt: the state and the schema to answer against.
   *
   * The schema is rendered compactly. Pretty-printed, it reads like a
   * template to fill in, and llama3.2 answers by echoing the template's own
   * keys (`"type"`, `"properties"`) rather than the values. Compact, it
   * reads as a shape to match, and the model answers correctly.
   */
  def userPrompt(state: String, schema: Json, questions: List[(QuestionId, Question[?])]): String =
    val listed = questions.map { (id, q) => s"  ${id.unwrap}: ${describe(q)}" }.mkString("\n")
    s"""Document:
$state

Answer these ${questions.size} questions about the document:
$listed

Respond with JSON matching this schema:
${schema.toJson}"""

  /**
   * One question, in prose.
   *
   * The schema says what shape the answer takes; this says what the
   * question *is*. Without it, a general-purpose model treats the whole
   * request as "here is a document and a template" and replies by asking
   * for the question instead of answering it.
   */
  private def describe(q: Question[?]): String =
    q match
      case c: Question.Choice[?] =>
        val options = c.criteria.options.keys.toList.sorted.mkString(", ")
        s"${instruction(c)}\n    options: $options"
      case sc: Question.Score[?] =>
        val levels = sc.criteria.levels.indices.map(i => s"$i").mkString(", ")
        s"${instruction(sc)}\n    levels: $levels"
      case n: Question.Noul[?] =>
        instruction(n)

  /** A question's instructions, as text. */
  private def instruction(q: Question[?]): String =
    Canonical.instructions(q) match
      case Json.Str(s) => s
      case other        => other.toJson

  /**
   * The JSON Schema for a set of questions.
   *
   * One property per question, named by the question id. The schema is what
   * constrains the model's output — Ollama's `json_schema` response format
   * makes the decode follow it, rather than hoping the model complies.
   *
   * The schema is deliberately plain: `type`, `properties` and `required`.
   * A richer schema - `additionalProperties: false`, `minimum`/`maximum` -
   * makes Ollama's constraint decoder reject the request outright on
   * llama3.2. The range is checked here instead, where a violation becomes
   * a `MalformedAnswer` rather than a transport error.
   */
  object AnswerSchema:

    /** The schema for a set of questions. */
    def forQuestions(questions: List[(QuestionId, Question[?])]): Json =
      Json.Obj(
        "type"         -> Json.Str("object"),
        "properties"   -> Json.Obj(questions.map { (id, q) => id.unwrap -> property(q) }*),
        "required"     -> Json.Arr(questions.map { (id, _) => Json.Str(id.unwrap) }*),
      )

    /** One question's property. */
    private def property(q: Question[?]): Json =
      q match
        case n: Question.Noul[?] =>
          Json.Obj(
            "type"       -> Json.Str("object"),
            "properties" -> Json.Obj("noul" -> numberField),
            "required"   -> Json.Arr(Json.Str("noul")),
          )

        case c: Question.Choice[?] =>
          val options = c.criteria.options.keys.toSeq
          Json.Obj(
            "type"       -> Json.Str("object"),
            "properties" -> Json.Obj(
              // The enum is what stops the model inventing an option: without
              // it, llama3.2 answers "INVOICE" for an option the criteria
              // call "invoice", and the answer cannot be decoded.
              "choice"       -> Json.Obj(
                "type" -> Json.Str("string"),
                "enum" -> Json.Arr(Chunk.fromIterable(options.map(Json.Str.apply))),
              ),
              "probabilities" -> Json.Obj(
                "type" -> Json.Str("object"),
                "properties" -> Json.Obj(Chunk.fromIterable(options.map(k => k -> numberField))),
                "required"   -> Json.Arr(Chunk.fromIterable(options.map(Json.Str.apply))),
              ),
              "confidence" -> numberField,
            ),
            "required" -> Json.Arr(Json.Str("choice"), Json.Str("probabilities"), Json.Str("confidence")),
          )

        case sc: Question.Score[?] =>
          val levels = sc.criteria.levels.indices.toSeq.map(i => i.toString -> numberField)
          Json.Obj(
            "type"       -> Json.Str("object"),
            "properties" -> Json.Obj(
              "score"        -> numberField,
              "probabilities" -> Json.Obj(
                "type" -> Json.Str("object"),
                "properties" -> Json.Obj(Chunk.fromIterable(levels)),
                "required"   -> Json.Arr(Chunk.fromIterable(sc.criteria.levels.indices.map(i => Json.Str(i.toString)))),
              ),
              "confidence" -> numberField,
            ),
            "required" -> Json.Arr(Json.Str("score"), Json.Str("probabilities"), Json.Str("confidence")),
          )

        // As above: every question subtype is matched, so only null is left.
        case null => Json.Obj("type" -> Json.Str("object"))

    /** A number between 0 and 1. */
    private val numberField: Json =
      Json.Obj("type" -> Json.Str("number"))
