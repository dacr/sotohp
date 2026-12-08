package fr.janalyse.sotohp.processor.model

import fr.janalyse.sotohp.model.{MediaFeatures, Original}

/** Result of computing a whole-image embedding for a photo.
  *
  * @param features
  *   `None` when the model run failed (see `status.successful`)
  * @param model
  *   the model that computed them (`None` = the historical DJL ResNet-18) - a backfill recomputes the others
  */
case class OriginalMediaFeatures(
  original: Original,
  status: ProcessedStatus,
  features: Option[MediaFeatures],
  model: Option[String] = None
) extends ProcessorResult
