package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.api.protocol.{ApiEvent, ApiEventAction}
import fr.janalyse.sotohp.core.LogContext
import fr.janalyse.sotohp.service.*
import zio.*
import zio.lmdb.LMDB

import java.time.OffsetDateTime

/** The heavy maintenance operations the user starts on demand from the settings - they used to be CLI only. */
enum OperationKind(val id: String, val title: String) {
  case FaceInference   extends OperationKind(OperationJournal.FaceInferenceId, "Face inference")
  case FaceClustering  extends OperationKind(OperationJournal.FaceClusteringId, "Face clustering")
  case MediaClustering extends OperationKind(OperationJournal.MediaClusteringId, "Photo clustering")
}

object OperationKind {
  def fromId(id: String): Option[OperationKind] = values.find(_.id == id)
}

enum OperationOutcome {
  case Completed, Stopped, Failed
}

/** One figure of an operation, ready to show : "Confirmed faces" -> "79,077" */
case class OperationFigure(label: String, value: String)

/** Where an operation is : `done`/`total` drive a progress bar when the phase has a known amount of work. */
case class OperationSnapshot(phase: String, done: Long, total: Long, figures: List[OperationFigure])

case class OperationRun(startedAt: OffsetDateTime, finishedAt: OffsetDateTime, outcome: OperationOutcome, snapshot: OperationSnapshot, failure: Option[String])

case class OperationStatus(
  kind: OperationKind,
  running: Boolean,
  stopping: Boolean,
  startedAt: Option[OffsetDateTime],
  snapshot: Option[OperationSnapshot],
  lastRun: Option[OperationRun],          // since the server started, whatever its outcome
  lastCompletedAt: Option[OffsetDateTime] // the end of the last completed run, from the settings or the CLI (journaled)
)

/** Runs the on-demand operations in the background, one at a time whatever its kind : they all load hundreds of
  * thousands of vectors into memory and hammer the same database. While one runs, an "operation" event is published
  * about once a second for the settings page to follow it, and the entities it changed are announced once it is over.
  *
  * Safe while users work : face inference re-reads every face before writing its inferred fields only, and the
  * clusterings replace their assignments at once at the end.
  */
trait OperationsRunner {

  /** None once started, Some(the operation already running) otherwise */
  def start(kind: OperationKind): UIO[Option[OperationKind]]

  /** Interrupts the operation of this kind if it is the running one : face inference keeps the faces already matched,
    * a clustering stores nothing.
    */
  def stop(kind: OperationKind): UIO[Unit]

  def statuses(): UIO[List[OperationStatus]]
}

object OperationsRunner {

  def start(kind: OperationKind): URIO[OperationsRunner, Option[OperationKind]] = ZIO.serviceWithZIO(_.start(kind))
  def stop(kind: OperationKind): URIO[OperationsRunner, Unit]                   = ZIO.serviceWithZIO(_.stop(kind))
  def statuses(): URIO[OperationsRunner, List[OperationStatus]]                 = ZIO.serviceWithZIO(_.statuses())

  private type Env = MediaService & LMDB

  private def fmt(n: Long): String = String.format(java.util.Locale.ENGLISH, "%,d", n)
  private def pct(d: Double): String = String.format(java.util.Locale.ENGLISH, "%.2f%%", d * 100)

  /** How one kind of operation runs, and how its typed progress is shown. */
  private trait Operation {
    type P
    def initial: P
    def run(progress: Ref[P]): ZIO[Env, Exception, Any]
    def snapshot(progress: P): OperationSnapshot
    def changedEntities: List[String] // announced once it is over
  }

  private object FaceInferenceOperation extends Operation {
    type P = FaceInferenceProgress
    def initial = FaceInferenceProgress()
    def run(progress: Ref[P]) =
      FaceInference.currentProfile().flatMap(profile => FaceInference.run(profile, progress))
    def snapshot(p: P) = {
      import FaceInferencePhase.*
      val phase = p.phase match {
        case Loading  => "Loading the faces and their vectors"
        case Indexing => "Indexing the confirmed faces"
        case Matching => "Matching the unconfirmed faces"
        case Clearing => "Clearing the guesses nothing supports anymore"
        case Done     => "Done"
      }
      OperationSnapshot(
        phase,
        p.checkedCount,
        if (p.phase == Loading || p.phase == Indexing) 0 else p.toCheckCount.toLong,
        List(
          p.profile.map(OperationFigure("Matching profile", _)),
          Option.when(p.knownCount > 0)(OperationFigure("Confirmed faces", fmt(p.knownCount))),
          Option.when(p.ignoredCount > 0)(OperationFigure("Ignored faces", fmt(p.ignoredCount))),
          Option.when(p.unknownCount > 0)(OperationFigure("Unconfirmed faces", fmt(p.unknownCount))),
          Option.when(p.unknownCount > 0)(OperationFigure("Already guessed before", fmt(p.alreadyInferredCount))),
          Option.when(p.phase != Loading && p.phase != Indexing)(OperationFigure("Newly named", fmt(p.newlyInferredCount))),
          Option.when(p.phase == Done)(OperationFigure("Stale guesses cleared", fmt(p.clearedCount)))
        ).flatten
      )
    }
    def changedEntities = List("face", "person")
  }

  private abstract class ClusteringOperation(what: String) extends Operation {
    type P = ClusteringProgress
    def initial = ClusteringProgress()
    def snapshot(p: P) = {
      import ClusteringPhase.*
      val phase = p.phase match {
        case Loading   => s"Loading the $what vectors"
        case Indexing  => "Indexing the vectors"
        case Searching => "Searching the neighbours of every vector"
        case Storing   => "Storing the clusters"
        case Done      => "Done"
      }
      val grouped = p.phase == Storing || p.phase == Done
      OperationSnapshot(
        phase,
        p.searchedCount,
        if (p.phase == Searching) p.vectorCount.toLong else 0,
        List(
          Option.when(p.radius > 0)(OperationFigure("Radius", f"${p.radius}%.3f")),
          Option.when(p.vectorCount > 0)(OperationFigure(s"${what.capitalize} vectors", fmt(p.vectorCount))),
          Option.when(grouped)(OperationFigure("Clusters", fmt(p.clusterCount))),
          Option.when(grouped)(OperationFigure(s"Clustered $what", fmt(p.clusteredCount))),
          Option.when(grouped)(OperationFigure("Largest cluster", fmt(p.largestCluster))),
          p.purity.map(v => OperationFigure("Purity", pct(v))),
          p.cohesion.map(v => OperationFigure("Cohesion", pct(v)))
        ).flatten
      )
    }
    def changedEntities = Nil // the cluster views stream their content when opened
  }

  private object FaceClusteringOperation extends ClusteringOperation("face") {
    def run(progress: Ref[P]) = FeaturesClustering.faceDefaults().flatMap(params => FeaturesClustering.clusterFaces(params, progress))
  }

  private object MediaClusteringOperation extends ClusteringOperation("photo") {
    def run(progress: Ref[P]) = FeaturesClustering.clusterMedias(FeaturesClustering.mediaDefaults, progress)
  }

  private def operationOf(kind: OperationKind): Operation = kind match {
    case OperationKind.FaceInference   => FaceInferenceOperation
    case OperationKind.FaceClustering  => FaceClusteringOperation
    case OperationKind.MediaClustering => MediaClusteringOperation
  }

  private case class Current(kind: OperationKind, startedAt: OffsetDateTime, snapshot: UIO[OperationSnapshot], fiber: Promise[Nothing, Fiber[Nothing, Unit]], stopping: Boolean)

  val live: ZLayer[MediaService & LMDB & EventBusService, Nothing, OperationsRunner] =
    ZLayer.scoped {
      for {
        env      <- ZIO.environment[MediaService & LMDB & EventBusService]
        scope    <- ZIO.scope
        current  <- Ref.make(Option.empty[Current])
        lastRuns <- Ref.make(Map.empty[OperationKind, OperationRun])
      } yield new OperationsRunner {

        private def publish(entity: String, id: Option[String] = None) =
          EventBusService.publish(ApiEvent(entity, id, ApiEventAction.updated)).provideEnvironment(env)

        private def execute(run: Current, operation: Operation, progress: Ref[operation.P]): UIO[Unit] = {
          val finish: ZIO[Any, Nothing, (OperationOutcome, Option[String])] => UIO[Unit] = outcomeOf =>
            for {
              (outcome, failure) <- outcomeOf
              now                <- Clock.currentDateTime
              snapshot           <- run.snapshot
              _                  <- lastRuns.update(_.updated(run.kind, OperationRun(run.startedAt, now, outcome, snapshot, failure)))
              _                  <- current.set(None)
              _                  <- (ZIO.logInfo("Operation finished") @@ LogContext.kv("operation" -> run.kind.id, "outcome" -> outcome.toString))
              _                  <- publish("operation", Some(run.kind.id))
              _                  <- ZIO.foreachDiscard(operation.changedEntities)(publish(_))
            } yield ()

          val ticker = (publish("operation", Some(run.kind.id)) *> ZIO.sleep(1.second)).forever

          ZIO
            .scoped(
              ticker.forkScoped *>
                (ZIO.logInfo("Operation started from the settings") @@ LogContext.kv("operation" -> run.kind.id)) *>
                operation.run(progress).provideEnvironment(env).exit
            )
            .flatMap {
              case Exit.Success(_)                            => finish(ZIO.succeed(OperationOutcome.Completed -> None))
              case Exit.Failure(cause) if cause.isInterrupted => finish(ZIO.succeed(OperationOutcome.Stopped -> None))
              case Exit.Failure(cause)                        =>
                finish(ZIO.logErrorCause("Operation failed", cause).as(OperationOutcome.Failed -> Option(cause.squash.getMessage).orElse(Some(cause.squash.toString))))
            }
            .onInterrupt(finish(ZIO.succeed(OperationOutcome.Stopped -> None)))
        }

        def start(kind: OperationKind): UIO[Option[OperationKind]] = {
          val operation = operationOf(kind)
          for {
            now      <- Clock.currentDateTime
            progress <- Ref.make[operation.P](operation.initial)
            promise  <- Promise.make[Nothing, Fiber[Nothing, Unit]]
            run       = Current(kind, now, progress.get.map(operation.snapshot), promise, stopping = false)
            busy     <- current.modify {
                          case None          => (None, Some(run))
                          case Some(running) => (Some(running.kind), Some(running))
                        }
            _        <- (execute(run, operation, progress).forkIn(scope).flatMap(promise.succeed) *> publish("operation", Some(kind.id))).when(busy.isEmpty)
          } yield busy
        }

        def stop(kind: OperationKind): UIO[Unit] =
          current
            .modify {
              case Some(run) if run.kind == kind && !run.stopping => (Some(run), Some(run.copy(stopping = true)))
              case other                                          => (None, other)
            }
            .flatMap {
              case Some(run) => publish("operation", Some(kind.id)) *> run.fiber.await.flatMap(_.interruptFork)
              case None      => ZIO.unit
            }

        def statuses(): UIO[List[OperationStatus]] =
          for {
            running  <- current.get
            snapshot <- ZIO.foreach(running)(_.snapshot)
            last     <- lastRuns.get
            journal  <- OperationJournal.lastRuns().provideEnvironment(env)
          } yield OperationKind.values.toList.map { kind =>
            val mine = running.filter(_.kind == kind)
            OperationStatus(
              kind = kind,
              running = mine.isDefined,
              stopping = mine.exists(_.stopping),
              startedAt = mine.map(_.startedAt),
              snapshot = snapshot.filter(_ => mine.isDefined),
              lastRun = last.get(kind),
              lastCompletedAt = journal.get(kind.id).map(_.finishedAt)
            )
          }
      }
    }
}
