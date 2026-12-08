package fr.janalyse.sotohp.processor

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import zio.*
import zio.test.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

object LocalAiModelsSpec extends BaseSpecDefault {

  /** A stub model server answering `routes` ("METHOD /path" -> (status, body)), 404 otherwise, and
    * recording the requests it got.
    */
  private def stubServer(routes: Map[String, (Int, String)]) =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val received = ConcurrentLinkedQueue[String]()
      val server   = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext(
        "/",
        (exchange: HttpExchange) => {
          val key            = s"${exchange.getRequestMethod} ${exchange.getRequestURI.getPath}"
          val requestBody    = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
          received.add(s"$key $requestBody".trim)
          val (status, body) = routes.getOrElse(key, (404, """{"error":{"code":404,"message":"Resource not found"}}"""))
          val bytes          = body.getBytes(StandardCharsets.UTF_8)
          exchange.sendResponseHeaders(status, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
          exchange.close()
        }
      )
      server.start()
      (s"http://127.0.0.1:${server.getAddress.getPort}", received, server)
    })((_, _, server) => ZIO.succeed(server.stop(0)))

  private val models  = "GET /v1/models"  -> (200, """{"object":"list","data":[{"id":"captioner","object":"model"},{"id":"faces","object":"model"}]}""")
  private val timeout = java.time.Duration.ofSeconds(5)

  override def spec = suite("LocalAI model loading")(
    test("a known model is loaded, and the load confirmed") {
      for {
        (url, received, _) <- stubServer(Map(models, "POST /backend/load" -> (200, """{"loaded":["captioner"],"message":"model loaded"}""")))
        loaded             <- LocalAiModels.ensureLoaded(s"$url/", "captioner", timeout)
      } yield assertTrue(loaded, received.asScala.toList.contains("""POST /backend/load {"model":"captioner"}"""))
    },
    test("an alias is loaded through its target, /backend/load doesn't follow aliases") {
      for {
        (url, received, _) <- stubServer(
                                Map(
                                  models,
                                  "GET /api/aliases"   -> (200, """[{"name":"local-vision-chat","target":"captioner"}]"""),
                                  "POST /backend/load" -> (200, """{"loaded":["captioner"],"message":"model loaded"}""")
                                )
                              )
        loaded             <- LocalAiModels.ensureLoaded(url, "local-vision-chat", timeout)
      } yield assertTrue(
        loaded,
        received.asScala.toList.contains("""POST /backend/load {"model":"captioner"}"""),
        !received.asScala.exists(_.contains("""{"model":"local-vision-chat"}"""))
      )
    },
    test("a model the server doesn't list isn't asked for, LocalAI would answer 200 anyway") {
      for {
        (url, received, _) <- stubServer(Map(models, "POST /backend/load" -> (200, """{"loaded":[""],"message":"model loaded"}""")))
        loaded             <- LocalAiModels.ensureLoaded(url, "unknown", timeout)
      } yield assertTrue(!loaded, !received.asScala.exists(_.startsWith("POST /backend/load")))
    },
    test("a server without explicit loads (Ollama, vLLM...) is not an error") {
      for {
        (url, _, _) <- stubServer(Map(models))
        loaded      <- LocalAiModels.ensureLoaded(url, "captioner", timeout)
      } yield assertTrue(!loaded)
    },
    test("a load failure is not an error") {
      for {
        (url, _, _) <- stubServer(Map(models, "POST /backend/load" -> (500, """{"loaded":[],"message":"cudaMalloc failed: out of memory"}""")))
        loaded      <- LocalAiModels.ensureLoaded(url, "captioner", timeout)
      } yield assertTrue(!loaded)
    },
    test("fltmia loads a model, an alias resolved by itself, and LocalAI's routes aren't tried") {
      for {
        (url, received, _) <- stubServer(Map("POST /api/models/local-vision-chat/load" -> (200, """{"model":"captioner","state":"loaded"}""")))
        loaded             <- LocalAiModels.ensureLoaded(url, "local-vision-chat", timeout)
      } yield assertTrue(loaded, !received.asScala.exists(r => r.contains("/backend/load") || r.contains("/api/aliases")))
    },
    test("fltmia refusing to load is not an error, and LocalAI's routes aren't tried") {
      for {
        (url, received, _) <- stubServer(
                                Map(
                                  "POST /api/models/captioner/load" ->
                                    (503, """{"error":{"message":"Not enough GPU memory","type":"server_error","code":"insufficient_vram"}}""")
                                )
                              )
        loaded             <- LocalAiModels.ensureLoaded(url, "captioner", timeout)
      } yield assertTrue(!loaded, !received.asScala.exists(_.contains("/backend/load")))
    },
    test("an unreachable server is not an error") {
      for {
        loaded <- LocalAiModels.ensureLoaded("http://127.0.0.1:1", "captioner", timeout) // 127.0.0.1:1 refuses connections
      } yield assertTrue(!loaded)
    }
  )
}
