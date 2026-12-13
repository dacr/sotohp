package fr.janalyse.sotohp.processor

import zio.*
import zio.ZIOAspect.*
import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.model.*
import fr.janalyse.sotohp.core.{CoreIssue, LogContext}
import fr.janalyse.sotohp.media.imaging.BasicImaging

import java.nio.file.Path
import wvlet.airframe.ulid.ULID

import java.awt.image.BufferedImage

case class FacesDetectionIssue(message: String, exception: Throwable) extends Exception(message, exception) with CoreIssue

// fltmia /api/faces wire types for the detection (only the fields used)
private case class FltmiaDetectRequest(model: String, image: String, min_score: Double, embed: Boolean)
private case class FltmiaDetectedFace(score: Double = 0, box: FltmiaRegion = FltmiaRegion())
private case class FltmiaDetectResponse(faces: List[FltmiaDetectedFace] = Nil)
private object FltmiaDetectRequest  { given JsonValueCodec[FltmiaDetectRequest] = JsonCodecMaker.make }
private object FltmiaDetectResponse { given JsonValueCodec[FltmiaDetectResponse] = JsonCodecMaker.make }

/** The faces of a photo, detected by fltmia (`POST /api/faces`, insightface's SCRFD) : their boxes in [0,1]
  * coordinates of the oriented image, each face cut and cached ; the embeddings are computed afterwards, from these
  * boxes ([[FaceFeaturesProcessor]]). The boxes detected before (RetinaFace, through DJL) stay as they are.
  *
  * A failure of the server itself ([[FltmiaUnavailableIssue]]) is propagated, nothing gets recorded : the photo is
  * tried again at the next synchronization. Stateless and thread-safe.
  */
class FacesProcessor(fltmia: Fltmia) extends Processor {

  override def close(): Unit = ()

  /** Loads the model on fltmia ahead of a batch of photos. Never fails. */
  def warmUp(): UIO[Boolean] = fltmia.warmUp(fltmia.config.facesModel)

  private def makeFaceId(original: Original): FaceId = {
    // Note: up 2^80 possible values for the same millis
    FaceId(ULID.ofMillis(original.timestamp.toInstant.toEpochMilli))
  }

  def extractThenCacheFaceImageFromOriginal(
    face: Face,
    originalImage: BufferedImage
  ): IO[FacesDetectionIssue, Unit] = {
    val (fixedX, fixedY, fixedWidth, fixedHeight) =
      FacesProcessor.croppedRectangle(face.box, originalImage.getWidth, originalImage.getHeight)

    ZIO
      .attempt(originalImage.getSubimage(fixedX, fixedY, fixedWidth, fixedHeight))
      .mapError(err => FacesDetectionIssue(s"Couldn't extract face from image [$fixedX, $fixedY, $fixedWidth, $fixedHeight]", err))
      .flatMap(buff =>
        ZIO
          .attempt(BasicImaging.save(face.path.path, buff))
          .mapError(err => FacesDetectionIssue(s"Couldn't save selected face from image [$fixedX, $fixedY, $fixedWidth, $fixedHeight]", err))
          .logError("Faces caching issue")
      )
  }

  def getOriginalBufferedImage(original: Original): IO[FacesDetectionIssue, BufferedImage] =
    getOriginalBufferedImage(original, original.orientation.map(_.rotationDegrees).getOrElse(0))

  /** Loads the original image and rotates it by the given number of degrees, instead of always
    * using `original.orientation` - needed whenever the effective rotation differs from the
    * original's EXIF orientation (e.g. a user-customized media orientation).
    */
  def getOriginalBufferedImage(original: Original, rotationDegrees: Int): IO[FacesDetectionIssue, BufferedImage] = {
    for {
      originalBufferedImage <- ZIO
                                 .attemptBlocking(BasicImaging.load(original.absoluteMediaPath))
                                 .mapError(th => FacesDetectionIssue("Unable to load original image", th))
      originalBufferedImage <- ZIO
                                 .attemptBlocking(BasicImaging.rotate(originalBufferedImage, rotationDegrees))
                                 .mapError(th => FacesDetectionIssue("Unable to rotate the image", th))
    } yield originalBufferedImage
  }

  def buildDetectedFace(original: Original, box: BoundingBox): IO[FacesDetectionIssue, Face] = {
    val faceId = makeFaceId(original)
    for {
      facePath <- getOriginalFaceFilePath(original, faceId)
                    .mapError(th => FacesDetectionIssue("Unable to get face cache path", th))
      _        <- ZIO
                    .attempt(facePath.toFile.getParentFile.mkdirs()) // TODO not optimal !!
                    .mapError(th => FacesDetectionIssue("Unable to create face path", th))
    } yield Face(
      box = box,
      path = FacePath(facePath),
      faceId = faceId,
      originalId = original.id,
      timestamp = original.timestamp,
      identifiedPersonId = None,
      inferredIdentifiedPersonId = None,
      inferredIdentifiedPersonConfidence = None,
      inferredTimestamp = None,
      inferredIgnore = None
    )
  }

  /** The boxes of the faces fltmia finds in the image of `dataUri`, the ones too small in the original (32 pixels)
    * left out.
    */
  private def detect(original: Original, dataUri: String): IO[CoreIssue, List[BoundingBox]] = {
    val request = FltmiaDetectRequest(model = fltmia.config.facesModel, image = dataUri, min_score = fltmia.config.facesMinScore, embed = false)
    fltmia
      .post("/api/faces", writeToArray(request))
      .flatMap(body =>
        ZIO
          .attempt(readFromString[FltmiaDetectResponse](body))
          .mapError(err => FacesDetectionIssue(s"Couldn't decode fltmia's faces: ${body.take(300)}", err))
      )
      .map(
        _.faces
          .filter { face =>
            val widthInOriginal  = original.dimension.map(_.width.value).getOrElse(0) * face.box.width
            val heightInOriginal = original.dimension.map(_.height.value).getOrElse(0) * face.box.height
            heightInOriginal >= 32 && widthInOriginal >= 32 // TODO hardcoded config
          }
          .map(face => BoundingBox(x = XAxis(face.box.x), y = YAxis(face.box.y), width = BoxWidth(face.box.width), height = BoxHeight(face.box.height)))
      )
  }

  private def doDetectFaces(original: Original, path: Path): IO[CoreIssue, List[Face]] = {
    for {
      dataUri               <- Fltmia.fileDataUri(path).mapError(th => FacesDetectionIssue("Couldn't read the photo", th))
      boxes                 <- detect(original, dataUri)
      detectedFaces         <- ZIO.foreach(boxes)(box => buildDetectedFace(original, box))
      originalBufferedImage <- getOriginalBufferedImage(original)
      _                     <- ZIO.foreachDiscard(detectedFaces)(face => extractThenCacheFaceImageFromOriginal(face, originalBufferedImage))
    } yield detectedFaces.filter(_.path.path.toFile.exists()) // filtering because already encounter saving issue - such as invalid colorspace errors
  }

  /** None when the photo couldn't be processed ; an unusable fltmia fails, so that nothing gets recorded. */
  private def attempted(detection: IO[CoreIssue, List[Face]]): IO[CoreIssue, Option[List[Face]]] =
    detection
      .tap(faces => ZIO.logInfo("Faces detected") @@ LogContext.kv("facesCount" -> faces.size))
      .map(Some(_))
      .catchAll {
        case err: FltmiaUnavailableIssue => ZIO.fail(err)
        case err                         => (ZIO.logWarning("Faces detection issue") @@ LogContext.kv("error" -> err)).as(None)
      }

  /** Extracts faces detected in the image represented by the provided original instance.
    *
    * @param original
    *   The original image metadata and associated details, used to locate and analyze the image file for face detection.
    */
  def extractFaces(original: Original): IO[CoreIssue, OriginalFaces] = {
    val logic = for {
      now        <- Clock.currentDateTime
      input      <- getOriginalBestInputFileForProcessors(original)
      mayBeFaces <- attempted(doDetectFaces(original, input))
      status      = ProcessedStatus(successful = mayBeFaces.isDefined, timestamp = now)
      faces       = mayBeFaces.getOrElse(Nil)
    } yield OriginalFaces(original, status, faces)
    logic
      @@ LogContext.original(original)
  }

  /** Detects faces using the provided buffered image instead of loading via the normalized cache.
    * Useful when the rotation to apply differs from `original.orientation` (e.g. user-customized media orientation).
    */
  def extractFaces(original: Original, originalImage: BufferedImage): IO[CoreIssue, OriginalFaces] = {
    val logic = for {
      now        <- Clock.currentDateTime
      mayBeFaces <- attempted(doDetectFaces(original, originalImage))
      status      = ProcessedStatus(successful = mayBeFaces.isDefined, timestamp = now)
      faces       = mayBeFaces.getOrElse(Nil)
    } yield OriginalFaces(original, status, faces)
    logic
      @@ LogContext.original(original)
  }

  /** Runs the face detector and returns raw bounding boxes only - no Face records, no faceId
    * allocation, no file writes. Useful to check where faces would be detected (e.g. to compare
    * against already-stored faces) without any side effect on disk or in the database.
    */
  def detectBoundingBoxes(original: Original, originalImage: BufferedImage): IO[FacesDetectionIssue, List[BoundingBox]] =
    detectBoxes(original, originalImage).mapError(th => FacesDetectionIssue("Unable to detect people faces", th))

  private def detectBoxes(original: Original, originalImage: BufferedImage): IO[CoreIssue, List[BoundingBox]] =
    Fltmia
      .imageDataUri(originalImage)
      .mapError(th => FacesDetectionIssue("Couldn't encode the photo", th))
      .flatMap(dataUri => detect(original, dataUri))

  private def doDetectFaces(original: Original, originalImage: BufferedImage): IO[CoreIssue, List[Face]] = {
    for {
      boxes         <- detectBoxes(original, originalImage)
      detectedFaces <- ZIO.foreach(boxes)(box => buildDetectedFace(original, box))
      _             <- ZIO.foreachDiscard(detectedFaces)(face => extractThenCacheFaceImageFromOriginal(face, originalImage))
    } yield detectedFaces.filter(_.path.path.toFile.exists())
  }

}

object FacesProcessor {

  /** The exact pixel rectangle `extractThenCacheFaceImageFromOriginal` cuts for `box` out of a
    * `width` x `height` image : truncating (not rounding) conversion from the normalized box, then
    * clamped to stay inside the image.
    *
    * Kept pure and shared so that a checker can predict the size of an already-written face crop
    * without re-cutting it - which is how a crop that was cut against the wrong rotation is spotted
    * (see the CLI's FaceOrientationAudit) : the two frames of a 90°-multiple rotation have swapped
    * dimensions, so the crop file's own size says which one it came from. Any drift between this
    * and the extraction above would silently turn that check into nonsense, hence the single
    * definition.
    *
    * @return
    *   (x, y, width, height) in pixels
    */
  def croppedRectangle(box: BoundingBox, width: Int, height: Int): (Int, Int, Int, Int) = {
    val x           = (box.x.value * width).toInt
    val y           = (box.y.value * height).toInt
    val boxWidth    = (box.width.value * width).toInt
    val boxHeight   = (box.height.value * height).toInt
    val fixedX      = if (x < 0) 0 else x
    val fixedY      = if (y < 0) 0 else y
    val fixedWidth  = if (fixedX + boxWidth < width) boxWidth else width - fixedX
    val fixedHeight = if (fixedY + boxHeight < height) boxHeight else height - fixedY
    (fixedX, fixedY, fixedWidth, fixedHeight)
  }

  def allocate(): IO[FacesDetectionIssue, FacesProcessor] =
    Fltmia
      .allocate()
      .map(FacesProcessor(_))
      .mapError(err => FacesDetectionIssue("Unable to allocate faces processor", err))
}
