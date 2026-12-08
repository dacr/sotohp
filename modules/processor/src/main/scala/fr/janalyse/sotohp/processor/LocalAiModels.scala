package fr.janalyse.sotohp.processor

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.sotohp.core.LogContext
import zio.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

// LocalAI wire types (only the fields we use) : GET /v1/models, GET /api/aliases, POST /backend/load.
private case class LocalAiModelEntry(id: String = "")
private case class LocalAiModelList(data: List[LocalAiModelEntry] = Nil)
private case class LocalAiAlias(name: String = "", target: String = "")
private case class LocalAiLoadRequest(model: String)
private case class LocalAiLoadResponse(loaded: List[String] = Nil, message: String = "")
private object LocalAiModelList    { given JsonValueCodec[LocalAiModelList]    = JsonCodecMaker.make }
private object LocalAiAlias        { given JsonValueCodec[List[LocalAiAlias]]  = JsonCodecMaker.make }
private object LocalAiLoadRequest  { given JsonValueCodec[LocalAiLoadRequest]  = JsonCodecMaker.make }
private object LocalAiLoadResponse { given JsonValueCodec[LocalAiLoadResponse] = JsonCodecMaker.make }

// fltmia wire types : POST /api/models/{name}/load, and its errors (their code is a string, LocalAI's a number).
private case class FltmiaLoaded(model: String = "", state: String = "")
private case class FltmiaErrorBody(code: String = "", message: String = "")
private case class FltmiaError(error: FltmiaErrorBody = FltmiaErrorBody())
private object FltmiaLoaded { given JsonValueCodec[FltmiaLoaded] = JsonCodecMaker.make }
private object FltmiaError  { given JsonValueCodec[FltmiaError] = JsonCodecMaker.make }

/** Loads models into a LocalAI or fltmia server's memory ahead of a batch, so that the first photo of
  * the batch doesn't pay the cold start - and its request timeout doesn't have to cover it.
  *
  * fltmia (the AI server replacing LocalAI) is asked first : `POST /api/models/{name}/load` resolves an
  * alias itself and answers once the model is loaded. A server that doesn't know that route is taken
  * for LocalAI :
  *
  * Only an optimization : LocalAI loads a model on its first request anyway, and unloads it again
  * once idle (its watchdog). So nothing here ever fails, and models are never unloaded from here,
  * the server being shared with other applications.
  *
  * `POST /backend/load` answers once the model is resident (instantly when it already is) and lists
  * what it loaded - but it also answers 200 for a model it doesn't know, hence the `/v1/models`
  * check first. Unlike the inference endpoints it doesn't follow aliases (LocalAI 5.2 : it starts a
  * useless backend named after the alias instead), so an alias is resolved to its target first,
  * through `GET /api/aliases`. `GET /backend/monitor` isn't used : it can't tell the state of a
  * llama.cpp model.
  */
object LocalAiModels {

  /** Asks the LocalAI server at `baseUrl` to load `model` (or the model it is an alias of) now,
    * waiting at most `timeout`.
    *
    * @return
    *   whether the server confirmed the model is loaded - false for a server that isn't LocalAI
    *   (Ollama, vLLM...), an unknown model or an unreachable server, which are only logged.
    */
  def ensureLoaded(baseUrl: String, model: String, timeout: java.time.Duration): UIO[Boolean] = {
    val base   = baseUrl.stripSuffix("/")
    val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build()

    def send(request: HttpRequest.Builder) =
      ZIO.attemptBlocking(client.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString()))

    // the model an alias stands for, or the model itself ; a server without aliases support answers 404
    val resolved: Task[String] =
      send(HttpRequest.newBuilder().uri(URI.create(s"$base/api/aliases")).GET())
        .map { response =>
          if (response.statusCode() / 100 != 2) model
          else readFromString[List[LocalAiAlias]](response.body()).find(_.name == model).map(_.target).filter(_.nonEmpty).getOrElse(model)
        }
        .orElseSucceed(model)

    def known(target: String): Task[Boolean] =
      send(HttpRequest.newBuilder().uri(URI.create(s"$base/v1/models")).GET()).flatMap { response =>
        if (response.statusCode() / 100 != 2) ZIO.fail(Exception(s"GET /v1/models answered HTTP ${response.statusCode()}"))
        else ZIO.attempt(readFromString[LocalAiModelList](response.body()).data.exists(_.id == target))
      }

    def load(target: String): Task[Boolean] =
      for {
        startedAt <- Clock.nanoTime
        response  <- send(
                       HttpRequest
                         .newBuilder()
                         .uri(URI.create(s"$base/backend/load"))
                         .header("Content-Type", "application/json")
                         .POST(HttpRequest.BodyPublishers.ofByteArray(writeToArray(LocalAiLoadRequest(target))))
                     )
        endedAt   <- Clock.nanoTime
        body       = Option(response.body()).getOrElse("")
        loaded     = response.statusCode() / 100 == 2 && readFromString[LocalAiLoadResponse](body).loaded.contains(target)
        _         <- if (loaded) ZIO.logInfo("Model loaded") @@ LogContext.kv("loadedModel" -> target, "durationMs" -> (endedAt - startedAt) / 1_000_000)
                     else ZIO.logWarning("Model load not confirmed by the server") @@ LogContext.kv("loadedModel" -> target, "status" -> response.statusCode(), "response" -> body.take(300))
      } yield loaded

    // Some(loaded) when the server is fltmia, None for any other server
    val fltmia: Task[Option[Boolean]] =
      for {
        startedAt <- Clock.nanoTime
        response  <- send(
                       HttpRequest
                         .newBuilder()
                         .uri(URI.create(s"$base/api/models/${java.net.URLEncoder.encode(model, "UTF-8").replace("+", "%20")}/load"))
                         .POST(HttpRequest.BodyPublishers.noBody())
                     )
        endedAt   <- Clock.nanoTime
        body       = Option(response.body()).getOrElse("")
        answer     = if (response.statusCode() / 100 == 2) scala.util.Try(readFromString[FltmiaLoaded](body)).toOption.filter(_.state == "loaded").map(loaded => Right(loaded.model))
                     else scala.util.Try(readFromString[FltmiaError](body)).toOption.filter(_.error.code.nonEmpty).map(refused => Left(refused.error.message))
        _         <- answer match {
                       case Some(Right(loaded)) => ZIO.logInfo("Model loaded") @@ LogContext.kv("loadedModel" -> loaded, "durationMs" -> (endedAt - startedAt) / 1_000_000)
                       case Some(Left(reason))  => ZIO.logWarning("Model load refused by the server") @@ LogContext.kv("status" -> response.statusCode(), "response" -> reason.take(300))
                       case None                => ZIO.unit
                     }
      } yield answer.map(_.isRight)

    val localAi =
      for {
        target <- resolved
        isKnown <- known(target)
        loaded <- if (isKnown) load(target)
                  else (ZIO.logWarning("Model unknown to the server, not loaded") @@ LogContext.kv("loadedModel" -> target, "models" -> s"$base/v1/models")).as(false)
      } yield loaded

    val logic = fltmia.flatMap {
      case Some(loaded) => ZIO.succeed(loaded)
      case None         => localAi
    }

    (logic @@ LogContext.kv("server" -> base, "model" -> model))
      .catchAllCause(cause => (ZIO.logWarning("Couldn't ask the server to load the model") @@ LogContext.kv("server" -> base, "model" -> model, "error" -> cause.squash.toString)).as(false))
  }
}
