package fr.janalyse.sotohp.processor

import fr.janalyse.sotohp.core.CoreIssue
import fr.janalyse.sotohp.processor.config.FltmiaConfig
import zio.*

import java.awt.image.BufferedImage
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import java.time.Duration
import java.util.Base64

/** fltmia could not be used at all (unreachable, timeout, server-side error, unknown model) : it says nothing about
  * the photo, so callers must not record it as an attempt.
  */
case class FltmiaUnavailableIssue(message: String, err: Option[Throwable] = None) extends Exception(message, err.orNull) with CoreIssue

/** fltmia refused the photo itself (a 4xx other than an unusable server) : recorded as a failed attempt. */
case class FltmiaRequestIssue(message: String) extends Exception(message) with CoreIssue

/** The calls to fltmia (`localnet-fltmia`), the AI models server : JSON posted, JSON answered. The requests are
  * tagged for its statistics (`X-Fltmia-Client: sotohp`) and as batch work, the interactive requests of the other
  * applications going first.
  */
class Fltmia(val config: FltmiaConfig) {

  private val timeout = Duration.ofSeconds(config.timeoutSeconds.toLong.max(1))

  /** Loads `model` into fltmia's memory ahead of a batch of photos (see [[LocalAiModels.ensureLoaded]]). Never fails. */
  def warmUp(model: String): UIO[Boolean] = LocalAiModels.ensureLoaded(config.baseUrl, model, timeout)

  private lazy val httpClient: HttpClient =
    HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(timeout)
      .build()

  /** The answer's body to `payload` posted to `path`, a 2xx expected. */
  def post(path: String, payload: Array[Byte]): IO[CoreIssue, String] = {
    val url     = s"${config.baseUrl.stripSuffix("/")}$path"
    val request = HttpRequest
      .newBuilder()
      .uri(URI.create(url))
      .timeout(timeout)
      .header("Content-Type", "application/json")
      .header("X-Fltmia-Client", "sotohp")
      .header("X-Fltmia-Priority", "batch")
      .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
      .build()
    ZIO
      .attemptBlocking(httpClient.send(request, HttpResponse.BodyHandlers.ofString()))
      .mapError(err => FltmiaUnavailableIssue(s"fltmia request to $url failed: ${err.getMessage}", Some(err)))
      .flatMap { response =>
        val status = response.statusCode()
        val body   = Option(response.body()).getOrElse("")
        if (status / 100 == 2) ZIO.succeed(body)
        else if (Fltmia.isServiceFailure(status)) ZIO.fail(FltmiaUnavailableIssue(s"fltmia returned HTTP $status for $path: ${body.take(300)}"))
        else ZIO.fail(FltmiaRequestIssue(s"fltmia returned HTTP $status for $path: ${body.take(300)}"))
      }
  }
}

object Fltmia {

  def allocate(): IO[CoreIssue, Fltmia] = FltmiaConfig.config.map(Fltmia(_))

  /** An unusable server rather than something wrong with the photo sent : server-side error, unknown model (404),
    * missing credentials, throttling, timeout.
    */
  def isServiceFailure(status: Int): Boolean =
    status >= 500 || Set(401, 403, 404, 408, 429).contains(status)

  private def dataUri(mime: String, bytes: Array[Byte]): String =
    s"data:$mime;base64,${Base64.getEncoder.encodeToString(bytes)}"

  /** An image file as a data URL, sent as it is (fltmia turns it by its EXIF orientation). */
  def fileDataUri(path: Path): Task[String] =
    ZIO.attemptBlocking {
      val name = path.getFileName.toString.toLowerCase
      val mime =
        if (name.endsWith(".png")) "image/png"
        else if (name.endsWith(".webp")) "image/webp"
        else if (name.endsWith(".heic") || name.endsWith(".heif")) "image/heic"
        else "image/jpeg"
      dataUri(mime, Files.readAllBytes(path))
    }

  /** An image as a JPEG data URL. */
  def imageDataUri(image: BufferedImage): Task[String] =
    ZIO.attemptBlocking(dataUri("image/jpeg", LocalAIFaceFeaturesProcessor.jpegBytes(image)))
}
