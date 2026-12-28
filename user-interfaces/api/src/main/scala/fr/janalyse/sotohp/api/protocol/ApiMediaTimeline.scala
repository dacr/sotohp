package fr.janalyse.sotohp.api.protocol

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import fr.janalyse.sotohp.model.MediaAccessKey
import fr.janalyse.sotohp.service.json.{*, given}
import sttp.tapir.Schema

import java.time.{Instant, LocalDate}

case class ApiMediaTimelineAnchor(
  offset: Long,
  accessKey: MediaAccessKey,
  timestamp: Instant
)

object ApiMediaTimelineAnchor {
  given JsonValueCodec[ApiMediaTimelineAnchor]                       = JsonCodecMaker.make
  given apiMediaTimelineAnchorSchema: Schema[ApiMediaTimelineAnchor] = Schema.derived[ApiMediaTimelineAnchor].name(Schema.SName("MediaTimelineAnchor"))
}

case class ApiMediaTimelineDay(
  date: LocalDate,
  count: Long
)

object ApiMediaTimelineDay {
  given JsonValueCodec[ApiMediaTimelineDay]                    = JsonCodecMaker.make
  given apiMediaTimelineDaySchema: Schema[ApiMediaTimelineDay] = Schema.derived[ApiMediaTimelineDay].name(Schema.SName("MediaTimelineDay"))
}

case class ApiMediaTimeline(
  total: Long,
  step: Int,
  anchors: List[ApiMediaTimelineAnchor],
  days: List[ApiMediaTimelineDay] // empty (absent from the JSON) unless a time zone was given
)

object ApiMediaTimeline {
  import ApiMediaTimelineAnchor.given
  import ApiMediaTimelineDay.given

  given JsonValueCodec[ApiMediaTimeline]                 = JsonCodecMaker.make
  given apiMediaTimelineSchema: Schema[ApiMediaTimeline] = Schema.derived[ApiMediaTimeline].name(Schema.SName("MediaTimeline"))
}
