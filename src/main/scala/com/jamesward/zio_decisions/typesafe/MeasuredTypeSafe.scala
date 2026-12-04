package com.jamesward.zio_decisions.typesafe

import com.jamesward.zio_decisions.DecisionModel
import com.jamesward.zio_decisions.Decisions
import com.jamesward.zio_decisions.Decisions.*
import com.jamesward.zio_decisions.internal.{Canonical, Codecs}
import zio.*
import zio.http.{Body, Client, Header, MediaType, Status, URL}
import zio.json.*
import zio.schema.codec.JsonCodec

import java.nio.charset.StandardCharsets.UTF_8

/**
 * A System One model that also reports its timings.
 *
 * The library's own `typesafe.TypeSafe` provider decodes the response into
 * `Wire.SystemOneResponse`, whose `usage` has only `input_tokens` and
 * `output_tokens`. Kev's response also carries `latency_ms`, and the
 * provider drops it.
 *
 * That number is worth having: it is the model's own latency, excluding
 * HTTP overhead, and it is the cleanest single measurement of "this model
 * decides quickly". This provider talks to the same
 * `POST /v1/systemone` endpoint with the same request body — it just keeps
 * the extra fields, and publishes them.
 *
 * The endpoint, model and key come from the environment, the same way the
 * other examples take them, so this is a drop-in for
 * `typesafe.TypeSafe.layer`.
 *
 * @param apiKey   the bearer token
 * @param model    the model id
 * @param client   the HTTP client
 * @param endpoint the server's base URL
 * @param timings  where the per-exchange timings are published
 */
final class MeasuredTypeSafeModel(
  apiKey:   TypeSafe.ApiKey,
  val defaultModel: ModelId,
  client:   Client,
  endpoint: URL,
  timings:  Ref[Option[MeasuredTypeSafe.Timings]],
) extends DecisionModel:

  val provider: String = TypeSafe.Provider

  private val authed: Client = client
    .url(endpoint)
    .addHeader(Header.Authorization.Bearer(apiKey.unwrap))
    .addHeader(Header.ContentType(MediaType.application.json))

  def decide(request: DecisionModel.Request): IO[Decisions.Error, DecisionModel.Decision] =
    val model = request.model.getOrElse(defaultModel)
    val body  = Wire.SystemOneRequest(Canonical.request(request.state, model.unwrap, request.questions))

    val started = java.lang.System.nanoTime()
    for
      response <- ZIO.scoped(
        authed.post(MeasuredTypeSafe.Path)(Body.fromChunk(Chunk.fromArray(body.body.toJson.getBytes(UTF_8))))
      ).mapError(Decisions.Error.Transport.apply).flatMap: reply =>
        reply.body.asString.mapError(Decisions.Error.Transport.apply).map(reply.status -> _)
      elapsed = (java.lang.System.nanoTime() - started) / 1000000
      wire   <- MeasuredTypeSafe.parse(response._1, response._2)
      answers <- ZIO.fromEither(MeasuredTypeSafe.decodeAll(request.questions, wire.answers))
      _      <- timings.set(
        Some(
          MeasuredTypeSafe.Timings(
            serverLatencyMs = wire.latencyMs.getOrElse(elapsed.toDouble),
            inputTokens = wire.usage.inputTokens,
            outputTokens = wire.usage.outputTokens,
            clientLatencyMs = elapsed,
          )
        )
      )
    yield
      DecisionModel.Decision(
        answers,
        ModelId(wire.model),
        Decisions.Usage(wire.usage.inputTokens, wire.usage.outputTokens),
      )

object MeasuredTypeSafe:

  /** The path of the System One endpoint. */
  val Path = "/v1/systemone"

  /** What a 400's body says when the request was more than the model takes. */
  private val TooLongMarker = "max_tokens_exceeded"

  /**
   * The measurements of one exchange.
   *
   * @param serverLatencyMs the model's own latency, excluding HTTP overhead
   * @param inputTokens     tokens read
   * @param outputTokens    tokens produced
   * @param clientLatencyMs the wall-clock time the client saw
   */
  final case class Timings(
    serverLatencyMs: Double,
    inputTokens:     Int,
    outputTokens:    Int,
    clientLatencyMs: Long,
  )

  /** The library's codec for the wire response, whose shape is fixed. */
  private val responseCodec = JsonCodec.schemaBasedBinaryCodec[Wire.SystemOneResponse](Codecs.codecConfig)

  /**
   * Parses the response, keeping the fields the library's wire type drops.
   *
   * The answers are decoded with the library's own schema codec, so they
   * are exactly what the library would have produced. The extra timing
   * field is read separately from the raw JSON, because the wire type does
   * not model it.
   */
  private[typesafe] def parse(status: Status, body: String): IO[Decisions.Error, MeasuredResponse] =
    if status.isSuccess then
      for
        wire   <- ZIO.fromEither(responseCodec.decode(Chunk.fromArray(body.getBytes(UTF_8))))
                     .mapError(e => Decisions.Error.Unexpected(status, s"Decode failed: $e"))
        extras <- ZIO.fromEither(body.fromJson[ExtraFields])
                     .mapError(e => Decisions.Error.Unexpected(status, s"Decode failed: $e"))
      yield MeasuredResponse(
        model     = wire.model,
        answers   = wire.answers,
        usage     = MeasuredUsage(wire.usage.inputTokens, wire.usage.outputTokens),
        latencyMs = extras.latencyMs,
      )
    else
      ZIO.fail(failure(status, body))

  /** The fields the library's wire type does not model. */
  private final case class ExtraFields(latencyMs: Option[Double]) derives JsonDecoder

  /**
   * The System One response, with the fields the library's wire type does
   * not model.
   *
   * `latency_ms` is Kev's own measurement of the model call, excluding HTTP
   * overhead.
   */
  private[typesafe] final case class MeasuredResponse(
    model:     String,
    answers:   Map[String, Wire.Answer],
    usage:     MeasuredUsage,
    latencyMs: Option[Double] = None,
  )

  /** Usage, plus the token counts a truncating server reports. */
  private[typesafe] final case class MeasuredUsage(
    @jsonField("input_tokens")  inputTokens:  Int,
    @jsonField("output_tokens") outputTokens: Int,
  )

  /**
   * Every asked question's wire answer, decoded as its question's kind.
   *
   * `TypeSafe` has this as a private method; `TypeSafe.decode` is
   * package-visible, so the fold is repeated here over it.
   */
  private[typesafe] def decodeAll(
    entries:    List[(QuestionId, Question[?])],
    wireAnswers: Map[String, Wire.Answer],
  ): Either[Decisions.Error, Map[QuestionId, DynamicAnswer]] =
    entries.foldLeft[Either[Decisions.Error, Map[QuestionId, DynamicAnswer]]](Right(Map.empty)):
      case (acc, (qid, question)) =>
        for
          answers    <- acc
          wireAnswer <- wireAnswers.get(qid.unwrap).toRight(Decisions.Error.MissingAnswer(qid))
          answer     <- TypeSafe.decode(qid, question, wireAnswer)
        yield answers.updated(qid, answer)

  /** An HTTP error as the library's. */
  private def failure(status: Status, body: String): Decisions.Error =
    if status.code == 400 && body.contains(TooLongMarker) then Decisions.Error.TooLong(body)
    else status.code match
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
   * A provider layer that keeps the timings.
   *
   * @param apiKey   the bearer token
   * @param model    the model id
   * @param endpoint the server's base URL
   * @param timings  where the per-exchange timings are published
   */
  def layer(
    apiKey:   TypeSafe.ApiKey,
    model:    ModelId,
    endpoint: URL,
    timings:  Ref[Option[Timings]],
  ): URLayer[Client, DecisionModel] =
    ZLayer.fromFunction((client: Client) => new MeasuredTypeSafeModel(apiKey, model, client, endpoint, timings))
