package fr.janalyse.sotohp.processor

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.sotohp.core.{CoreIssue, LogContext}
import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.model.*
import zio.*
import zio.ZIOAspect.*

trait MediaFeaturesIssue(message: String, mayBeErr: Option[Throwable]) extends Exception with CoreIssue
case class MediaFeaturesGeneralIssue(message: String)                 extends MediaFeaturesIssue(message, None)
case class MediaFeaturesExtractIssue(message: String, err: Throwable) extends MediaFeaturesIssue(message, Some(err))

// fltmia /v1/embeddings wire types (OpenAI's shape, an image as input ; only the fields used)
private case class FltmiaImageUrl(url: String)
private case class FltmiaImagePart(image_url: FltmiaImageUrl, `type`: String = "image_url")
private case class FltmiaImageEmbeddingRequest(model: String, input: List[FltmiaImagePart])
private case class FltmiaEmbedding(embedding: Array[Float] = Array.empty, index: Int = 0)
private case class FltmiaEmbeddingResponse(data: List[FltmiaEmbedding] = Nil)
private object FltmiaImageEmbeddingRequest {
  given JsonValueCodec[FltmiaImageEmbeddingRequest] = JsonCodecMaker.make(CodecMakerConfig.withTransientDefault(false))
}
private object FltmiaEmbeddingResponse     { given JsonValueCodec[FltmiaEmbeddingResponse] = JsonCodecMaker.make }

/** Computes one whole-image embedding per photo, used for visual similarity search and clustering of similar
  * photos : fltmia's multimodal embeddings model (`POST /v1/embeddings` with the image as input,
  * Qwen3-VL-Embedding-2B), texts and images in one space. The vectors are tagged with the model's name : the ones of
  * another model (the historical DJL ResNet-18, tagged `None`) are never compared with them, and recomputed.
  *
  * A failure of the server itself ([[FltmiaUnavailableIssue]]) is propagated, nothing gets recorded : the photo is
  * tried again at the next synchronization. Stateless and thread-safe.
  */
class MediaFeaturesProcessor(fltmia: Fltmia) extends Processor {

  override def close(): Unit = ()

  /** Loads the model on fltmia ahead of a batch of photos. Never fails. */
  def warmUp(): UIO[Boolean] = fltmia.warmUp(fltmia.config.mediaFeaturesModel)

  /** The tag stored with the vectors this processor computes. */
  def modelTag: Option[String] = Some(fltmia.config.mediaFeaturesModel)

  /** Extract the embedding vector for a single photo, from the normalized rendition as it is. */
  def extractMediaFeatures(original: Original): IO[CoreIssue, OriginalMediaFeatures] =
    extractMediaFeatures(original, extraRotationDegrees = 0)

  private def embed(dataUri: String): IO[CoreIssue, Array[Float]] = {
    val request = FltmiaImageEmbeddingRequest(model = fltmia.config.mediaFeaturesModel, input = List(FltmiaImagePart(FltmiaImageUrl(dataUri))))
    fltmia
      .post("/v1/embeddings", writeToArray(request))
      .flatMap(body =>
        ZIO
          .attempt(readFromString[FltmiaEmbeddingResponse](body))
          .mapError(err => MediaFeaturesExtractIssue(s"Couldn't decode fltmia's embedding: ${body.take(300)}", err))
      )
      .flatMap(response =>
        ZIO
          .fromOption(response.data.headOption.map(_.embedding).filter(_.nonEmpty))
          .orElseFail(MediaFeaturesGeneralIssue("fltmia answered no embedding"))
      )
      .map(MediaFeaturesProcessor.normalized)
  }

  /** Extract the embedding vector for a single photo.
    *
    * The photo has to be embedded the way it is meant to be seen. The normalized rendition this reads is baked by
    * `NormalizeProcessor` with the *original's* EXIF orientation only, so a media the user rotated by hand needs the
    * remaining turn applied here (`extraRotationDegrees`, the effective rotation minus the original's) ; pass 0 and
    * the image is sent untouched, which is the case for every photo whose orientation was never overridden.
    *
    * On a failure of the photo the returned `OriginalMediaFeatures` has `status.successful = false` and `features =
    * None` (a batch sync is never stopped by one bad photo) ; an unusable fltmia fails, nothing gets recorded.
    */
  def extractMediaFeatures(original: Original, extraRotationDegrees: Int): IO[CoreIssue, OriginalMediaFeatures] = {
    val dataUri: IO[CoreIssue, String] =
      if (extraRotationDegrees == 0)
        getOriginalBestInputFileForProcessors(original).flatMap(path =>
          Fltmia.fileDataUri(path).mapError(err => MediaFeaturesExtractIssue("Couldn't read the photo", err))
        )
      else
        loadOriginalBestInputFileForProcessors(original)
          .flatMap(image =>
            ZIO
              .attemptBlocking(BasicImaging.rotate(image, extraRotationDegrees))
              .flatMap(Fltmia.imageDataUri)
              .mapError(err => MediaFeaturesExtractIssue("Couldn't rotate the photo", err))
          )
    val logic = for {
      now         <- Clock.currentDateTime
      mayBeVector <- dataUri
                       .flatMap(embed)
                       .map(Some(_))
                       .catchAll {
                         case err: FltmiaUnavailableIssue => ZIO.fail(err)
                         case err                         => (ZIO.logWarning("Media features issue") @@ LogContext.kv("error" -> err)).as(None)
                       }
      status       = ProcessedStatus(successful = mayBeVector.isDefined, timestamp = now)
      features     = mayBeVector.map(vector => MediaFeatures(originalId = original.id, features = vector, model = modelTag))
    } yield OriginalMediaFeatures(original, status, features, modelTag)

    logic
      @@ LogContext.original(original)
  }
}

object MediaFeaturesProcessor {

  /** `vector` L2-normalized, so that the cosine similarity is a plain dot product. */
  def normalized(vector: Array[Float]): Array[Float] = {
    val norm = math.sqrt(vector.foldLeft(0d)((sum, v) => sum + v.toDouble * v)).toFloat
    if (norm == 0f) vector else vector.map(_ / norm)
  }

  def allocate(): IO[MediaFeaturesExtractIssue, MediaFeaturesProcessor] =
    Fltmia
      .allocate()
      .map(MediaFeaturesProcessor(_))
      .mapError(err => MediaFeaturesExtractIssue("Unable to allocate media features processor", err))

  /** The model tag the configured processor stores with its vectors, without allocating it. */
  def configuredModelTag: IO[CoreIssue, Option[String]] =
    fr.janalyse.sotohp.processor.config.FltmiaConfig.config.map(config => Some(config.mediaFeaturesModel))
}
