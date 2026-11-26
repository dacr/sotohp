package fr.janalyse.sotohp.api.protocol

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import sttp.tapir.Schema

import java.time.OffsetDateTime

// The erahs album mirroring a portfolio, see ErahsSyncService.
case class ApiErahsPublication(
  configured: Boolean,           // false when the API has no erahs token : nothing can be published
  publicationId: Option[String], // none while the portfolio is not published on erahs
  url: Option[String],           // the public page of the album
  published: Boolean,            // public on erahs (an empty album is kept unpublished)
  itemCount: Int,
  skippedCount: Int,             // portfolio assets which can't be published (videos)
  syncing: Boolean,              // a sync is pending or running
  lastSyncAt: Option[OffsetDateTime],
  lastError: Option[String]
)

object ApiErahsPublication {
  given JsonValueCodec[ApiErahsPublication] = JsonCodecMaker.make
  given Schema[ApiErahsPublication]         = Schema.derived[ApiErahsPublication].name(Schema.SName("ErahsPublication"))
}
