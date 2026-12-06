package fr.janalyse.sotohp.service

import fr.janalyse.sotohp.service.json.{*, given}
import zio.*
import zio.lmdb.LMDB
import zio.lmdb.json.LMDBCodecJson
import zio.lmdb.schema.LMDBSchema

import java.time.OffsetDateTime

/** The last completed run of a maintenance operation (face inference, face clustering, photo clustering), whoever
  * started it : the settings of the user interface or the CLI.
  */
case class OperationRecord(
  operation: String,
  startedAt: OffsetDateTime,
  finishedAt: OffsetDateTime
) derives LMDBCodecJson, LMDBSchema

object OperationJournal {

  val FaceInferenceId   = "face-inference"
  val FaceClusteringId  = "face-clustering"
  val MediaClusteringId = "media-clustering"

  private val collectionName = "operationRuns"

  private def collection =
    LMDB.collectionCreate[String, OperationRecord](collectionName, failIfExists = false)

  /** Never fails the operation it journals : a journal problem is only logged. */
  def record(operation: String, startedAt: OffsetDateTime): URIO[LMDB, Unit] =
    (for {
      now <- Clock.currentDateTime
      col <- collection
      _   <- col.upsertOverwrite(operation, OperationRecord(operation, startedAt, now))
    } yield ()).catchAll(err => ZIO.logWarning(s"Couldn't journal the operation $operation : $err"))

  /** Wraps an operation : its run is journaled once it has completed. */
  def journaled[R, E, A](operation: String)(effect: ZIO[R, E, A]): ZIO[R & LMDB, E, A] =
    Clock.currentDateTime.flatMap(startedAt => effect.tap(_ => record(operation, startedAt)))

  def lastRuns(): URIO[LMDB, Map[String, OperationRecord]] =
    collection
      .flatMap(_.collect())
      .map(_.map(record => record.operation -> record).toMap)
      .catchAll(err => ZIO.logWarning(s"Couldn't read the operations journal : $err").as(Map.empty))
}
