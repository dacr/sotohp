package fr.janalyse.sotohp.api.protocol

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.json.{*, given}
import sttp.tapir.Schema

import java.time.OffsetDateTime

case class ApiAsset(
  originalId: OriginalId,
  selectedBox: Option[ApiBoundingBox],
  description: Option[AssetDescription],
  addedAt: Option[OffsetDateTime] = None,  // read only: when it joined the portfolio
  timestamp: Option[OffsetDateTime] = None // read only: its photo's timestamp (shoot date)
)

object ApiAsset {
  given JsonValueCodec[ApiAsset] = JsonCodecMaker.make

  given apiAssetSchema: Schema[ApiAsset] = Schema.derived[ApiAsset].name(Schema.SName("Asset"))
}
