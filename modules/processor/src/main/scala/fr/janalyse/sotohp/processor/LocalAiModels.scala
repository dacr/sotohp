package fr.janalyse.sotohp.processor

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.sotohp.core.LogContext
import zio.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

// LocalAI wire types (only the fields we use) : GET /v1/models, POST /backend/load.
private case class LocalAiModelEntry(id: String = "")
private case class LocalAiModelList(data: List[LocalAiModelEntry] = Nil)
private case class LocalAiLoadRequest(model: String)
private case class LocalAiLoadResponse(loaded: List[String] = Nil, message: String = "")
private object LocalAiModelList    { given JsonValueCodec[LocalAiModelList]    = JsonCodecMaker.make }
private object LocalAiLoadRequest  { given JsonValueCodec[LocalAiLoadRequest]  = JsonCodecMaker.make }
private object LocalAiLoadResponse { given JsonValueCodec[LocalAiLoadResponse] = JsonCodecMaker.make }

/** Loads models into a LocalAI server's memory ahead of a batch, so that the first photo of the batch
  * doesn't pay the cold start - and its request timeout doesn't have to cover it.
  *
  * Only an optimization : LocalAI loads a model on its first request anyway, and unloads it again
  * once idle (its watchdog). So nothing here ever fails, and models are never unloaded from here,
  * the server being shared with other applications.
  *
  * `POST /backend/load` answers once the model is resident (instantly when it already is) and lists
  * what it loaded - but it also answers 200 for a model it doesn't know, hence the `/v1/models`
  * check first. `GET /backend/monitor` isn't used : it can't tell the state of a llama.cpp model.
  */
object LocalAiModels {

  /** Asks the LocalAI server at `baseUrl` to load `model` now, waiting at most `timeout`.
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

    val known: Task[Boolean] =
      send(HttpRequest.newBuilder().uri(URI.create(s"$base/v1/models")).GET()).flatMap { response =>
        if (response.statusCode() / 100 != 2) ZIO.fail(Exception(s"GET /v1/models answered HTTP ${response.statusCode()}"))
        else ZIO.attempt(readFromString[LocalAiModelList](response.body()).data.exists(_.id == model))
      }

    val load: Task[Boolean] =
      for {
        startedAt <- Clock.nanoTime
        response  <- send(
                       HttpRequest
                         .newBuilder()
                         .uri(URI.create(s"$base/backend/load"))
                         .header("Content-Type", "application/json")
                         .POST(HttpRequest.BodyPublishers.ofByteArray(writeToArray(LocalAiLoadRequest(model))))
                     )
        endedAt   <- Clock.nanoTime
        body       = Option(response.body()).getOrElse("")
        loaded     = response.statusCode() / 100 == 2 && readFromString[LocalAiLoadResponse](body).loaded.contains(model)
        _         <- if (loaded) ZIO.logInfo("Model loaded") @@ LogContext.kv("durationMs" -> (endedAt - startedAt) / 1_000_000)
                     else ZIO.logWarning("Model load not confirmed by the server") @@ LogContext.kv("status" -> response.statusCode(), "response" -> body.take(300))
      } yield loaded

    val logic =
      known.flatMap {
        case true  => load
        case false => (ZIO.logWarning("Model unknown to the server, not loaded") @@ LogContext.kv("models" -> s"$base/v1/models")).as(false)
      }

    (logic @@ LogContext.kv("server" -> base, "model" -> model))
      .catchAllCause(cause => (ZIO.logWarning("Couldn't ask the server to load the model") @@ LogContext.kv("server" -> base, "model" -> model, "error" -> cause.squash.toString)).as(false))
  }
}
