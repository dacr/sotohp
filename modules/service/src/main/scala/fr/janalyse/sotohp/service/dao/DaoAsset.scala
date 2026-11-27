package fr.janalyse.sotohp.service.dao

import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.json.{*, given}
import zio.lmdb.json.LMDBCodecJson
import zio.lmdb.schema.LMDBSchema

import java.time.OffsetDateTime

case class DaoAsset(
  originalId: OriginalId,
  selectedBox: Option[DaoBoundingBox],
  description: Option[AssetDescription],
  addedAt: Option[OffsetDateTime] = None
) derives LMDBCodecJson, LMDBSchema
