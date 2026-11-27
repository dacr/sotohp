package fr.janalyse.sotohp.model

import java.time.OffsetDateTime

case class Asset(
  originalId: OriginalId,
  selectedBox: Option[BoundingBox],
  description: Option[AssetDescription],
  addedAt: Option[OffsetDateTime] = None,  // when it joined the portfolio, unknown for the assets added before it was kept
  timestamp: Option[OffsetDateTime] = None // its media's retained timestamp (shoot date), given when read, never stored
)
