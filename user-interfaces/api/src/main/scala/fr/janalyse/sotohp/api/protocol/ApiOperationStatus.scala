package fr.janalyse.sotohp.api.protocol

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import fr.janalyse.sotohp.api.{OperationFigure, OperationKind, OperationOutcome, OperationRun, OperationSnapshot, OperationStatus}
import fr.janalyse.sotohp.service.json.given
import io.scalaland.chimney.Transformer
import io.scalaland.chimney.dsl.*
import sttp.tapir.Schema

import java.time.OffsetDateTime

case class ApiOperationFigure(label: String, value: String)

object ApiOperationFigure {
  given JsonValueCodec[ApiOperationFigure] = JsonCodecMaker.make
  given Schema[ApiOperationFigure]         = Schema.derived[ApiOperationFigure].name(Schema.SName("OperationFigure"))
}

case class ApiOperationSnapshot(
  phase: String,
  done: Long,
  total: Long, // 0 when the phase has no known amount of work
  figures: List[ApiOperationFigure]
)

object ApiOperationSnapshot {
  given JsonValueCodec[ApiOperationSnapshot] = JsonCodecMaker.make
  given Schema[ApiOperationSnapshot]         = Schema.derived[ApiOperationSnapshot].name(Schema.SName("OperationSnapshot"))
}

case class ApiOperationRun(
  startedAt: OffsetDateTime,
  finishedAt: OffsetDateTime,
  outcome: String, // "completed" | "stopped" | "failed"
  snapshot: ApiOperationSnapshot,
  failure: Option[String]
)

object ApiOperationRun {
  given JsonValueCodec[ApiOperationRun] = JsonCodecMaker.make
  given Schema[ApiOperationRun]         = Schema.derived[ApiOperationRun].name(Schema.SName("OperationRun"))
}

case class ApiOperationStatus(
  kind: String, // "face-inference" | "face-clustering" | "media-clustering"
  title: String,
  running: Boolean,
  stopping: Boolean,
  startedAt: Option[OffsetDateTime],
  snapshot: Option[ApiOperationSnapshot],
  lastRun: Option[ApiOperationRun],
  lastCompletedAt: Option[OffsetDateTime]
)

object ApiOperationStatus {
  given Transformer[OperationOutcome, String] = _.toString.toLowerCase

  def fromStatus(status: OperationStatus): ApiOperationStatus =
    status
      .into[ApiOperationStatus]
      .withFieldComputed(_.kind, _.kind.id)
      .withFieldComputed(_.title, _.kind.title)
      .transform

  given JsonValueCodec[ApiOperationStatus] = JsonCodecMaker.make
  given listCodec: JsonValueCodec[List[ApiOperationStatus]] = JsonCodecMaker.make
  given Schema[ApiOperationStatus]         = Schema.derived[ApiOperationStatus].name(Schema.SName("OperationStatus"))
}
