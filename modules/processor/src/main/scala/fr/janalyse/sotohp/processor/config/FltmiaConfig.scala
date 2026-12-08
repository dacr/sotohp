package fr.janalyse.sotohp.processor.config

import fr.janalyse.sotohp.core.ConfigInvalid
import zio.*
import zio.config.*
import zio.config.magnolia.*

/** Configuration of the AI models served by fltmia (`localnet-fltmia`) for the photos : faces detection, objects
  * detection and whole-image embeddings (visual similarity). The face embeddings have their own configuration
  * ([[FaceFeaturesConfig]]), the captions too ([[CaptionerConfig]]).
  *
  * @param baseUrl            fltmia's base URL (no trailing slash)
  * @param timeoutSeconds     per-request timeout (a cold model load can be slow)
  * @param facesModel         faces detector (`POST /api/faces`), e.g. "insightface-buffalo-l"
  * @param facesMinScore      faces detected with a lower confidence are ignored
  * @param objectsModel       objects detector (`POST /api/objects`), e.g. "rf-detr-medium"
  * @param objectsMinScore    objects detected with a lower confidence are ignored
  * @param mediaFeaturesModel whole-image embeddings model (`POST /v1/embeddings`, images), e.g.
  *                           "qwen3-vl-embedding-2b" ; its name tags the stored vectors
  */
case class FltmiaConfig(
  baseUrl: String,
  timeoutSeconds: Int,
  facesModel: String,
  facesMinScore: Double,
  objectsModel: String,
  objectsMinScore: Double,
  mediaFeaturesModel: String
)

object FltmiaConfig {
  private val derivedConfig =
    deriveConfig[FltmiaConfig]
      .mapKey(toKebabCase)
      .nested("sotohp", "processors", "fltmia")

  val config =
    ZIO
      .config(derivedConfig)
      .mapError(err => ConfigInvalid("Couldn't build FltmiaConfig", err))
}
