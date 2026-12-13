package fr.janalyse.sotohp.processor

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.sotohp.core.{CoreIssue, LogContext}
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.model.*
import zio.*
import zio.ZIOAspect.*

case class ObjectsDetectionIssue(message: String, exception: Throwable) extends Exception(message, exception) with CoreIssue

// fltmia's box, in [0,1] coordinates of the oriented image (shared by the faces and objects answers)
private case class FltmiaRegion(x: Double = 0, y: Double = 0, width: Double = 0, height: Double = 0)
private object FltmiaRegion { given JsonValueCodec[FltmiaRegion] = JsonCodecMaker.make }

// fltmia /api/objects wire types (only the fields used)
private case class FltmiaObjectsRequest(model: String, image: String, min_score: Double)
private case class FltmiaObject(label: String = "", score: Double = 0, box: FltmiaRegion = FltmiaRegion())
private case class FltmiaObjectsResponse(objects: List[FltmiaObject] = Nil)
private object FltmiaObjectsRequest  { given JsonValueCodec[FltmiaObjectsRequest] = JsonCodecMaker.make }
private object FltmiaObjectsResponse { given JsonValueCodec[FltmiaObjectsResponse] = JsonCodecMaker.make }

/** The objects of a photo (COCO labels, as YOLOv5's were), detected by fltmia (`POST /api/objects`, RF-DETR) on
  * the normalized rendition ; their boxes in [0,1] coordinates of the oriented image.
  *
  * A failure of the server itself ([[FltmiaUnavailableIssue]]) is propagated, nothing gets recorded : the photo is
  * tried again at the next synchronization. Stateless and thread-safe.
  */
class ObjectsDetectionProcessor(fltmia: Fltmia) extends Processor {

  override def close(): Unit = ()

  /** Loads the model on fltmia ahead of a batch of photos. Never fails. */
  def warmUp(): UIO[Boolean] = fltmia.warmUp(fltmia.config.objectsModel)

  private def doDetectObjects(dataUri: String): IO[CoreIssue, List[Something]] = {
    val request = FltmiaObjectsRequest(model = fltmia.config.objectsModel, image = dataUri, min_score = fltmia.config.objectsMinScore)
    fltmia
      .post("/api/objects", writeToArray(request))
      .flatMap(body =>
        ZIO
          .attempt(readFromString[FltmiaObjectsResponse](body))
          .mapError(err => ObjectsDetectionIssue(s"Couldn't decode fltmia's objects: ${body.take(300)}", err))
      )
      .map(_.objects.map { o =>
        Something(
          name = o.label.trim,
          probability = o.score,
          box = BoundingBox(x = XAxis(o.box.x), y = YAxis(o.box.y), width = BoxWidth(o.box.width), height = BoxHeight(o.box.height))
        )
      })
  }

  /** The objects of the given original, `status.successful = false` when the photo couldn't be processed ; fails
    * with [[FltmiaUnavailableIssue]] when fltmia can't be used.
    */
  def extractObjects(original: Original): IO[CoreIssue, OriginalDetectedObjects] = {
    val logic = for {
      now          <- Clock.currentDateTime
      input        <- getOriginalBestInputFileForProcessors(original)
      mayBeObjects <- Fltmia
                        .fileDataUri(input)
                        .mapError(err => ObjectsDetectionIssue("Couldn't read the photo", err))
                        .flatMap(doDetectObjects)
                        .tap(objs => ZIO.logInfo("Objects found") @@ LogContext.kv("objectsCount" -> objs.size, "objects" -> objs.map(o => s"${o.name}(${(o.probability * 100).toInt}%)").mkString(",")))
                        .map(Some(_))
                        .catchAll {
                          case err: FltmiaUnavailableIssue => ZIO.fail(err)
                          case err                         => (ZIO.logWarning("Objects detection issue") @@ LogContext.kv("error" -> err)).as(None)
                        }
      status        = ProcessedStatus(successful = mayBeObjects.isDefined, timestamp = now)
      objects       = mayBeObjects.getOrElse(Nil)
    } yield OriginalDetectedObjects(original, status, objects)

    logic
      @@ LogContext.original(original)
  }

}

object ObjectsDetectionProcessor {

  def allocate(): IO[ObjectsDetectionIssue, ObjectsDetectionProcessor] =
    Fltmia
      .allocate()
      .map(ObjectsDetectionProcessor(_))
      .mapError(err => ObjectsDetectionIssue("Unable to allocate objects detection processor", err))
}
