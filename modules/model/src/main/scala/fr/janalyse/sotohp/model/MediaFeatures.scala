package fr.janalyse.sotohp.model

/** A whole-image feature vector (embedding) computed from a photo, used for visual
  * similarity search and clustering of similar photos.
  *
  * @param originalId
  *   the photo this vector describes
  * @param features
  *   the embedding, L2-normalised so cosine similarity is a plain dot product
  * @param model
  *   the model that computed it (`None` = the historical DJL ResNet-18) ; vectors of different models live in
  *   different spaces and are never compared
  */
case class MediaFeatures(
  originalId: OriginalId,
  features: Array[Float],
  model: Option[String] = None
)
