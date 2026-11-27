package fr.janalyse.sotohp.api.erahs

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import sttp.client4.*
import sttp.model.{MediaType, StatusCode}
import zio.*

// The few erahs (https://erahs.code-examples.org/) API calls an album mirror needs, authenticated by
// an erahs API token (created on its /profile page with a long lifetime, for a service). See the
// erahs OpenAPI spec (/api/openapi.json) for the full contract.

/** Where a photo was taken, decimal degrees; erahs keeps it private, only its owner reads it back. */
case class ErahsPosition(latitude: Double, longitude: Double, altitude: Option[Double] = None)

/** `takenAt` is the shooting date in the photo's local time (`2019-07-14T18:30:00`), public : it orders the albums. */
case class ErahsItem(name: String, description: String = "", takenAt: Option[String] = None, position: Option[ErahsPosition] = None)

/** `positions` (by item name) are only given to the publication's owner. */
case class ErahsPublication(
  id: String,
  kind: String,
  title: String = "",
  summary: String = "",
  items: List[ErahsItem] = Nil,
  published: Boolean = false,
  positions: Map[String, ErahsPosition] = Map.empty
)

private case class ErahsCreate(kind: String, title: String, summary: String)
private case class ErahsItemUpdate(name: String, description: String, takenAt: Option[String], position: Option[ErahsPosition])
private case class ErahsUpdate(title: String, summary: String, items: List[ErahsItemUpdate])
private case class ErahsPublished(published: Boolean)
private case class ErahsErrorBody(code: Option[String] = None, error: Option[String] = None)

/** An erahs answer other than a success; `code` is erahs' machine-readable error (`not_yours`, `too_many_files`...). */
case class ErahsError(status: Int, code: Option[String], message: String) extends Exception(message) {
  def isNotFound: Boolean     = status == StatusCode.NotFound.code
  def isUnauthorized: Boolean = status == StatusCode.Unauthorized.code || status == StatusCode.Forbidden.code
}

class ErahsClient(baseUrl: String, token: String, backend: Backend[Task]) {
  private given JsonValueCodec[ErahsPublication] = JsonCodecMaker.make
  private given JsonValueCodec[ErahsItem]        = JsonCodecMaker.make
  private given JsonValueCodec[ErahsCreate]      = JsonCodecMaker.make
  private given JsonValueCodec[ErahsUpdate]      = JsonCodecMaker.make
  private given JsonValueCodec[ErahsPublished]   = JsonCodecMaker.make
  private given JsonValueCodec[ErahsErrorBody]   = JsonCodecMaker.make

  private val api = baseUrl.stripSuffix("/") + "/api"

  /** The public address of a publication. */
  def publicationUrl(id: String): String = s"${baseUrl.stripSuffix("/")}/p/$id"

  private def call[O](request: Request[String], what: String)(decode: String => O): Task[O] =
    request
      .auth
      .bearer(token)
      .readTimeout(scala.concurrent.duration.Duration(2, "minutes"))
      .send(backend)
      .flatMap { response =>
        if (response.code.isSuccess) ZIO.attempt(decode(response.body))
        else {
          val body = scala.util.Try(readFromString[ErahsErrorBody](response.body)).toOption
          ZIO.fail(ErahsError(response.code.code, body.flatMap(_.code), s"erahs $what failed (${response.code.code}) : ${body.flatMap(_.error).getOrElse(response.body.take(200))}"))
        }
      }

  private def json[I: JsonValueCodec](request: PartialRequest[Either[String, String]], in: I) =
    request.body(writeToString(in)).contentType(MediaType.ApplicationJson).response(asStringAlways)

  def get(id: String): Task[ErahsPublication] =
    call(basicRequest.get(uri"$api/publications/$id").response(asStringAlways), "get publication")(readFromString[ErahsPublication](_))

  def createAlbum(title: String, summary: String): Task[ErahsPublication] =
    call(json(basicRequest, ErahsCreate("album", title, summary)).post(uri"$api/me/publications"), "create publication")(readFromString[ErahsPublication](_))

  /** Title, summary, and the items in their new order with their descriptions, shooting dates and positions (kept
    * when absent) : the ones left out are deleted.
    */
  def update(id: String, title: String, summary: String, items: List[ErahsItem]): Task[ErahsPublication] = {
    val in = ErahsUpdate(title, summary, items.map(i => ErahsItemUpdate(i.name, i.description, i.takenAt, i.position)))
    call(json(basicRequest, in).put(uri"$api/me/publications/$id"), "update publication")(readFromString[ErahsPublication](_))
  }

  def setPublished(id: String, published: Boolean): Task[ErahsPublication] =
    call(json(basicRequest, ErahsPublished(published)).put(uri"$api/me/publications/$id/published"), "publish")(readFromString[ErahsPublication](_))

  /** Adds a picture, appended at the end, with its shooting date and position (the JPEG has no metadata); returns the
    * name erahs gave it.
    */
  def upload(id: String, fileName: String, jpeg: Array[Byte], takenAt: Option[String], position: Option[ErahsPosition]): Task[ErahsItem] = {
    val file     = multipart("file", jpeg).fileName(fileName).contentType(MediaType.ImageJpeg)
    val metadata =
      takenAt.map(multipart("takenAt", _)).toList ++
        position.toList.flatMap(p =>
          List(multipart("latitude", p.latitude.toString), multipart("longitude", p.longitude.toString)) ++ p.altitude.map(a => multipart("altitude", a.toString))
        )
    val request  = basicRequest.post(uri"$api/me/publications/$id/files").multipartBody(file :: metadata).response(asStringAlways)
    call(request, "upload")(readFromString[ErahsItem](_))
  }

  def delete(id: String): Task[Unit] =
    call(basicRequest.delete(uri"$api/me/publications/$id").response(asStringAlways), "delete publication")(_ => ())
}
