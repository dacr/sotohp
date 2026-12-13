package fr.janalyse.sotohp.service

import fr.janalyse.sotohp.core.FileSystemSearch
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.model.SynchronizeStatus
import wvlet.airframe.ulid.ULID
import zio.*
import zio.lmdb.LMDB
import zio.test.*

import java.nio.file.{Files, Path, StandardCopyOption}
import scala.jdk.CollectionConverters.*

object MediaServiceMoveTest extends BaseSpecDefault {

  private val testSamples = Path.of(scala.util.Properties.envOrElse("PHOTOS_TEST_SAMPLES", "samples"), "dataset3")

  /** A copy of the samples, the tests move files around in it. */
  private val samplesCopy: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val target = Files.createTempDirectory("sotohp-move-test")
      Files.walk(testSamples).iterator().asScala.foreach { source =>
        val destination = target.resolve(testSamples.relativize(source).toString)
        if (Files.isDirectory(source)) Files.createDirectories(destination)
        else Files.copy(source, destination)
      }
      target
    })(target => ZIO.attemptBlocking(Files.walk(target).iterator().asScala.toList.reverse.foreach(Files.delete)).ignore)

  private def move(base: Path, from: String, to: String): Task[Unit] =
    ZIO.attemptBlocking {
      Files.createDirectories(base.resolve(to).getParent)
      Files.move(base.resolve(from), base.resolve(to), StandardCopyOption.ATOMIC_MOVE)
    }.unit

  private def copy(base: Path, from: String, to: String): Task[Unit] =
    ZIO.attemptBlocking {
      Files.createDirectories(base.resolve(to).getParent)
      Files.copy(base.resolve(from), base.resolve(to))
    }.unit

  private def synchronize(addedThoseLastDays: Option[Int] = None): ZIO[MediaService, Any, SynchronizeStatus] =
    TestClock.adjust(1.hour) *> MediaService.synchronizeStart(addedThoseLastDays) *> MediaService.synchronizeWait() *> MediaService.synchronizeStatus()

  private def mediaAt(store: Store, relativePath: String): ZIO[MediaService, Any, MediaTuple] =
    for {
      original <- MediaService.originalList().filter(o => o.store.id == store.id && o.mediaPath.path == Path.of(relativePath)).runHead.someOrFail(s"no original at $relativePath")
      media    <- MediaService.mediaGet(original.id).someOrFail(s"no media for $relativePath")
    } yield media

  private val firstPath  = "2012/2012-08-18 vacances dans le jura/IMG_5393.JPG"
  private val movedPath  = "2013/2013-01-01 jura photos moved here/IMG_5393.JPG"
  private val copiedFrom = "2007/2007-06-24 paysage est france/IMG_1317.JPG"
  private val copiedTo   = "2008/2008-01-01 a copy/IMG_1317.JPG"

  def suiteMove = suite("Synchronize moved files")(
    test("a moved file keeps its original id and its data, and goes to its new bag") {
      for {
        base          <- samplesCopy
        owner         <- MediaService.ownerCreate(None, FirstName("John"), LastName("Doe"), None)
        store         <- MediaService.storeCreate(None, None, owner.id, BaseDirectoryPath(base), None, None)
        firstStatus   <- synchronize()
        beforeTuple   <- mediaAt(store, firstPath)
        before         = beforeTuple.media
        _             <- MediaService.mediaUpdate(beforeTuple.key, before.copy(description = Some(MediaDescription("Jura")), starred = Starred(true)))
        _             <- ZIO.attemptBlocking(base.resolve(firstPath).toFile.setLastModified(java.time.Instant.parse("2012-08-18T12:00:00Z").toEpochMilli))
        _             <- move(base, firstPath, movedPath)
        movedFile      = base.resolve(movedPath)
        modifiedAt    <- ZIO.attemptBlocking(movedFile.toFile.lastModified())
        changedAt     <- ZIO.attemptBlocking(FileSystemSearch.lastChanged(movedFile))
        nowMillis     <- ZIO.succeed(java.lang.System.currentTimeMillis())
        movedStatus   <- synchronize(Some(1)) // ------ the file has moved, a quick scan finds it : its status change time is recent
        afterMove     <- mediaAt(store, movedPath).map(_.media)
        stableStatus  <- synchronize() // ------ nothing changed since
        afterStable   <- mediaAt(store, movedPath).map(_.media)
        _             <- move(base, movedPath, firstPath)
        backStatus    <- synchronize() // ------ moved back where it was first found
        afterBack     <- mediaAt(store, firstPath).map(_.media)
        originalCount <- MediaService.originalCount()
        medias        <- MediaService.mediaList().runCollect
      } yield assertTrue(
        firstStatus.toProcessCount == 13,
        firstStatus.movedCount == 0,
        nowMillis - modifiedAt > 365L * 24 * 3600 * 1000, // a move keeps the old modification time
        nowMillis - changedAt < 3600L * 1000,             // but the change time is recent
        movedStatus.movedCount == 1,
        movedStatus.toProcessCount == 0, // already processed, nothing to do again
        movedStatus.problemCount == movedStatus.unavailableSteps.size, // none but an AI server down, the pending analyses being retried
        afterMove.original.id == before.original.id,
        afterMove.description.contains(MediaDescription("Jura")),
        afterMove.starred == Starred(true),
        afterMove.bag.map(_.name.text).contains("2013/2013-01-01 jura photos moved here"),
        before.bag.map(_.name.text).contains("2012/2012-08-18 vacances dans le jura"),
        stableStatus.movedCount == 0,
        stableStatus.toProcessCount == 0,
        afterStable.original.id == before.original.id,
        backStatus.movedCount == 1,
        backStatus.toProcessCount == 0,
        afterBack.original.id == before.original.id,
        afterBack.bag.map(_.id) == before.bag.map(_.id),
        afterBack.description.contains(MediaDescription("Jura")),
        originalCount == 13,
        medias.size == 13
      )
    },
    test("a copy of a file still there is a new original") {
      for {
        base   <- samplesCopy
        owner  <- MediaService.ownerCreate(None, FirstName("Jane"), LastName("Doe"), None)
        store  <- MediaService.storeCreate(None, None, owner.id, BaseDirectoryPath(base), None, None)
        _      <- synchronize()
        source <- mediaAt(store, copiedFrom).map(_.media)
        _      <- copy(base, copiedFrom, copiedTo)
        status <- synchronize()
        copied <- mediaAt(store, copiedTo).map(_.media)
      } yield assertTrue(
        status.movedCount == 0,
        status.toProcessCount == 1,
        copied.original.id != source.original.id
      )
    }
  )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suiteMove
      .provideShared(
        LMDB.liveWithDatabaseName(s"sotohp-db-for-unit-tests-${getClass.getCanonicalName}-${ULID.newULID}") >>> MediaService.live,
        configProvider >>> SearchService.live,
        Scope.default
      )
      @@ TestAspect.sequential
}
