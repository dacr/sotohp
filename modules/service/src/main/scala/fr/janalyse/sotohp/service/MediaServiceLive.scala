package fr.janalyse.sotohp.service

import fr.janalyse.sotohp.core.{CoreIssue, FileSystemSearch, FileSystemSearchCoreConfig, HashOperations, LogContext, MediaBuilder, OriginalBuilder, OriginalIssue, SearchFilter}
import fr.janalyse.sotohp.model.{FaceId, PersonId, *}
import fr.janalyse.sotohp.processor.{
  CaptionIssue,
  CaptionProcessor,
  CaptionServiceUnavailableIssue,
  FaceFeaturesIssue,
  FaceFeaturesProcessor,
  FaceFeaturesServiceUnavailableIssue,
  FltmiaUnavailableIssue,
  FacesDetectionIssue,
  FacesProcessor,
  GeoPlaceResolver,
  GeocodingIssue,
  MediaFeaturesIssue,
  MediaFeaturesProcessor,
  MiniaturizeProcessor,
  NormalizeProcessor,
  ObjectsDetectionIssue,
  ObjectsDetectionProcessor
}
import fr.janalyse.sotohp.processor.model.*
import fr.janalyse.sotohp.processor.config.CacheDataConfig
import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.search.model.MediaBag
import json.*
import fr.janalyse.sotohp.service.dao.*
import fr.janalyse.sotohp.service.model.*
import fr.janalyse.sotohp.service.model.SynchronizeAction.{Stop, WaitForCompletion}
import wvlet.airframe.ulid.ULID
import zio.*
import zio.lmdb.{GetErrors, IdxKey, IndexErrors, LMDB, LMDBCodec, LMDBCollection, StorageSystemError, StorageUserError}
import zio.lmdb.keycodecs.{KeyCodec, KeyCodecError, KeyTypeId}
import zio.lmdb.vector.VectorMetric
import zio.stream.{Stream, ZStream}
import io.scalaland.chimney.dsl.*

import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.{Instant, OffsetDateTime, ZoneId}
import java.util.UUID
import java.util.regex.Pattern
import scala.annotation.tailrec
import scala.util.{Failure, Success, Try}
import zio.lmdb.keycodecs.timestamp.TimestampCodec.given
import zio.lmdb.keycodecs.uuidv7.UUIDv7.given
import zio.lmdb.keycodecs.ulid.ULIDCodec.given
import zio.lmdb.keycodecs.geo.GeoCodec.given
import zio.lmdb.keycodecs.geo.GEOTools

type LMDBIssues = StorageUserError | StorageSystemError | IndexErrors

/** The synchronization run in progress, and how to ask it to stop at the next media. */
private[service] case class SynchronizeRunHandle(fiber: Fiber[Nothing, Unit], stop: Promise[Nothing, Unit])

/** An original whose file is gone, a candidate for a moved file of the same content. */
private[service] case class VanishedOriginal(originalId: OriginalId, mediaPath: OriginalPath)

private[service] type VanishedOriginals = Map[(StoreId, OriginalHash), List[VanishedOriginal]]

class MediaServiceLive private (
  lmdb: LMDB,
  search: SearchService,
  collections: MediaServiceDatabase,
  processors: MediaServiceProcessors,
  cacheDirectory: java.nio.file.Path, // sotohp.processors.data-cache.directory
  // ------------------------
  synchronizeStatusRef: Ref[SynchronizeStatus],
  synchronizeCompletionsRef: Ref[Chunk[Long]], // processing phase start then completed medias, epoch millis
  synchronizeRunRef: Ref.Synchronized[Option[SynchronizeRunHandle]]
) extends MediaService {

  // -------------------------------------------------------------------------------------------------------------------

  // The normalized photos and the faces are stored with their absolute path, which goes stale once the cache
  // directory moves: they are always read from the configured cache directory instead.
  private def daoFaceToFace(daoFace: DaoDetectedFace): Face = {
    val face = daoFace.transformInto[Face]
    face.copy(path = FacePath(MediaServiceLive.rebaseCachePath(cacheDirectory, face.path.path)))
  }

  private def daoMedia2Media(daoMedia: DaoMedia): IO[ServiceIssue, Media] = {
    for {
      original <- originalGet(daoMedia.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${daoMedia.originalId}"))
      bag      <- ZIO.foreach(daoMedia.bagId)(bagId => bagGet(bagId).some.mapError(err => ServiceDatabaseIssue(s"Couldn't fetch bag : $err")))
      media     = daoMedia
                    .into[Media]
                    .withFieldConst(_.original, original)
                    .withFieldConst(_.bag, bag)
                    .transform
    } yield media
  }

  private def buildMediaAccessKey(media: Media): MediaAccessKey = MediaAccessKey(media.timestamp, media.original.id)

  /** The key of a stored media is the one of the timeline index : its stored timestamp, which a recomputed one
    * may differ from until the media is written again (a synchronization does it).
    */
  private def storedMediaAccessKey(daoMedia: DaoMedia): MediaAccessKey = MediaAccessKey(daoMedia.timestamp.toInstant, daoMedia.originalId)

  private def daoMediaToMediaTuple(daoMedia: DaoMedia) = {
    daoMedia2Media(daoMedia)
      .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't convert back stored media: $err")))
      .map(media => storedMediaAccessKey(daoMedia) -> media)
  }

  override def mediaList(): Stream[ServiceStreamIssue, MediaTuple] = {
    val medias = for {
      firstKey <- collections.originalIdByTimestamp
                    .head()
                    .map(_.map((key, originalId) => key))
                    .mapError(err => ServiceStreamInternalIssue(s"Couldn't reach first key : $err"))
      stream    = firstKey
                    .map(key => collections.originalIdByTimestamp.indexed(key, limitToKey = false))
                    .getOrElse(ZStream.empty)
                    .mapZIO { case ((timestamp, originalId), _) =>
                      collections.medias
                        .fetch(originalId)
                        .some
                        .flatMap(daoMedia2Media)
                        .map(media => MediaAccessKey(timestamp, originalId) -> media)
                    }
                    .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect medias : $err"))
    } yield stream

    ZStream.unwrapScoped(medias)
  }

  // Walks the GEO index so only medias that actually have a location are
  // touched, and projects each one into the slim MediaLocation shape used
  // by the map tab. Skips the Original+Bags join and EXIF/keywords —
  // ~20x smaller payload than mediaList for the same set of medias.
  override def mediaLocationList(): Stream[ServiceStreamIssue, MediaLocation] = {
    val locations = for {
      firstKey <- collections.originalIdByLocation
                    .head()
                    .map(_.map((key, _) => key))
                    .mapError(err => ServiceStreamInternalIssue(s"Couldn't reach first location key : $err"))
      stream    = firstKey
                    .map(key => collections.originalIdByLocation.indexed(key, limitToKey = false))
                    .getOrElse(ZStream.empty)
                    .mapZIO { case (_, originalId) =>
                      collections.medias
                        .fetch(originalId)
                        .flatMap {
                          // location must be defined for entries in this index
                          case Some(daoMedia) if daoMedia.location.isDefined =>
                            // The original is read only for the few medias turned by hand: the map
                            // shows their miniatures, baked with the original's orientation only.
                            val displayRotation = daoMedia.orientation match {
                              case None              => ZIO.none
                              case Some(orientation) =>
                                collections.originals
                                  .fetch(originalId)
                                  .map { daoOriginal =>
                                    val baked = daoOriginal.flatMap(_.orientation).map(_.rotationDegrees).getOrElse(0)
                                    val delta = ((orientation.rotationDegrees - baked) % 360 + 360) % 360
                                    Option(delta).filter(_ != 0)
                                  }
                            }
                            displayRotation.map(rotation =>
                              daoMedia.location.map(loc =>
                                MediaLocation(
                                  accessKey = MediaAccessKey(daoMedia.timestamp.toInstant, originalId),
                                  latitude = loc.latitude,
                                  longitude = loc.longitude,
                                  shootDateTime = daoMedia.shootDateTime,
                                  starred = daoMedia.starred,
                                  bagId = daoMedia.bagId,
                                  displayRotation = rotation
                                )
                              )
                            )
                          case _                                              => ZIO.none
                        }
                    }
                    .collect { case Some(loc) => loc }
                    .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect media locations : $err"))
    } yield stream

    ZStream.unwrapScoped(locations)
  }

  override def mediaFind(nearKey: MediaAccessKey): IO[ServiceIssue, Option[MediaTuple]] = {
    // TODO temporary implementation
    mediaNext(nearKey)
      .orElse(mediaPrevious(nearKey))
  }

  override def mediaSearch(keywordsFilter: Set[Keyword]): Stream[ServiceStreamIssue, MediaTuple] = {
    // TODO temporary implementation
    mediaList()
      .filter(mediaTuple => keywordsFilter.forall(mediaTuple.media.allKeywords.contains))
  }

  override def mediaFirst(): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.originalIdByTimestamp
      .head()
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get first media from index: $err"))
      .some
      .flatMap { (_, originalId) =>
        collections.medias
          .fetch(originalId)
          .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't get media: $err")))
          .someOrFail(None)
          .flatMap(daoMediaToMediaTuple)
      }
      .unsome
      .logError("Couldn't get first media")
  }

  override def mediaPrevious(nearKey: MediaAccessKey): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.originalIdByTimestamp
      .previous(nearKey.toNative)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get previous media from index: $err"))
      .some
      .flatMap { (_, originalId) =>
        collections.medias
          .fetch(originalId)
          .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't get media: $err")))
          .someOrFail(None)
          .flatMap(daoMediaToMediaTuple)
      }
      .unsome
      .logError("Couldn't get previous media") @@ LogContext.kv("nearKey" -> nearKey)
  }

  override def mediaNext(nearKey: MediaAccessKey): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.originalIdByTimestamp
      .next(nearKey.toNative)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get next media from index: $err"))
      .some
      .flatMap { (_, originalId) =>
        collections.medias
          .fetch(originalId)
          .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't get media: $err")))
          .someOrFail(None)
          .flatMap(daoMediaToMediaTuple)
      }
      .unsome
      .logError("Couldn't get next media") @@ LogContext.kv("nearKey" -> nearKey)
  }

  override def mediaLast(): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.originalIdByTimestamp
      .last()
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get last media from index: $err"))
      .some
      .flatMap { (_, originalId) =>
        collections.medias
          .fetch(originalId)
          .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't get media: $err")))
          .someOrFail(None)
          .flatMap(daoMediaToMediaTuple)
      }
      .unsome
      .logError("Couldn't get last media")
  }

  // Walk the (timestamp, originalId) index from `fromKey` in the requested
  // direction, emitting up to `limit` items as a stream. Collecting the index
  // entries inside a single LMDB read transaction means the per-step cursor
  // open/close stays in the microsecond range — vs. the client doing N HTTP
  // round-trips, each paying request/response/serialization latency.
  override def mediaStream(fromKey: MediaAccessKey, backward: Boolean, limit: Int, inclusive: Boolean): Stream[ServiceStreamIssue, MediaTuple] = {
    val safeLimit = math.max(0, limit)
    val collectKeys: IO[ServiceStreamIssue, List[(Instant, OriginalId)]] =
      collections.originalIdByTimestamp
        .readOnly { ops =>
          def loop(currentKey: (Instant, OriginalId), remaining: Int, acc: List[(Instant, OriginalId)]): IO[zio.lmdb.FetchErrors, List[(Instant, OriginalId)]] = {
            if (remaining <= 0) ZIO.succeed(acc.reverse)
            else {
              val step = if (backward) ops.previous(currentKey) else ops.next(currentKey)
              step.flatMap {
                case None              => ZIO.succeed(acc.reverse)
                case Some((newKey, _)) => loop(newKey, remaining - 1, newKey :: acc)
              }
            }
          }
          val startKey = fromKey.toNative
          // `inclusive` makes `fromKey` itself the first emitted item, which is what lets a caller
          // treat a known key as the exact start of a page (see mediaTimeline's anchors) instead of
          // "one before the page". Guarded by an index lookup so a stale/unknown key still behaves
          // like the exclusive walk rather than emitting a phantom entry.
          val seed: IO[zio.lmdb.FetchErrors, (Int, List[(Instant, OriginalId)])] =
            if (!inclusive || safeLimit == 0) ZIO.succeed(safeLimit -> Nil)
            else
              ops.fetch(startKey).map {
                case Some(_) => (safeLimit - 1) -> List(startKey)
                case None    => safeLimit       -> Nil
              }
          seed.flatMap((remaining, acc) => loop(startKey, remaining, acc))
        }
        .mapError(err => ServiceStreamInternalIssue(s"Couldn't walk media timestamp index: $err"))

    ZStream
      .fromIterableZIO(collectKeys)
      .mapZIO { case (timestamp, originalId) =>
        collections.medias
          .fetch(originalId)
          .mapError(err => ServiceStreamInternalIssue(s"Couldn't fetch media: $err"))
          .flatMap {
            case None           => ZIO.fail(ServiceStreamInternalIssue(s"Media $originalId is in the timestamp index but missing from the medias collection"))
            case Some(daoMedia) =>
              daoMedia2Media(daoMedia)
                .mapError(err => ServiceStreamInternalIssue(s"Couldn't convert media: $err"))
                .map(media => MediaAccessKey(timestamp, originalId) -> media)
          }
      }
  }

  // Walks the whole (timestamp, originalId) index newest-first, touching only index keys — no
  // `medias` fetch, no join — and reports the exact total plus every `step`-th key. That gives a
  // client two things it cannot get from a cursor-only API: the real number of medias (so a
  // virtualized grid can size its scrollbar correctly up front) and a seek table turning any
  // absolute offset into a key it can stream from, in one round trip instead of walking there.
  // Cost is one read transaction of N cursor steps (microseconds each) and a result of N/step
  // entries, so `step` trades payload size against how many extra items a client must skip.
  // With a time zone the same walk also counts the medias of each calendar day : a client can lay out
  // one section per day exactly, before reading any media.
  override def mediaTimeline(step: Int, daysZone: Option[ZoneId]): IO[ServiceIssue, MediaTimeline] = {
    val safeStep = math.max(1, step)

    def countDay(timestamp: Instant, days: List[MediaTimelineDay]): List[MediaTimelineDay] =
      daysZone match {
        case None       => Nil
        case Some(zone) =>
          val date = timestamp.atZone(zone).toLocalDate
          days match {
            case day :: older if day.date == date => day.copy(count = day.count + 1L) :: older
            case _                                => MediaTimelineDay(date, 1L) :: days
          }
      }

    collections.originalIdByTimestamp
      .readOnly { ops =>
        def loop(currentKey: Option[(Instant, OriginalId)], count: Long, acc: List[MediaTimelineAnchor], days: List[MediaTimelineDay]): IO[zio.lmdb.FetchErrors, MediaTimeline] = {
          currentKey match {
            case None                          => ZIO.succeed(MediaTimeline(total = count, step = safeStep, anchors = acc.reverse, days = days.reverse))
            case Some(key @ (timestamp, oid))  =>
              val nextAcc =
                if (count % safeStep == 0) MediaTimelineAnchor(offset = count, accessKey = MediaAccessKey(timestamp, oid), timestamp = timestamp) :: acc
                else acc
              ops.previous(key).flatMap(found => loop(found.map((k, _) => k), count + 1L, nextAcc, countDay(timestamp, days)))
          }
        }
        ops.last().flatMap(found => loop(found.map((k, _) => k), 0L, Nil, Nil))
      }
      .mapError(err => ServiceDatabaseIssue(s"Couldn't walk media timestamp index: $err"))
      .logError("Couldn't build the media timeline")
  }

  override def mediaGet(key: MediaAccessKey): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.medias
      .fetch(key.toNative.originalId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch media : $err"))
      .some
      .flatMap(daoMediaToMediaTuple)
      .unsome
      .logError("Couldn't fetch media") @@ LogContext.kv("mediaAccessKey" -> key.asString)
  }

  def mediaGet(id: OriginalId): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.medias
      .fetch(id)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch media : $err"))
      .some
      .flatMap(daoMediaToMediaTuple)
      .unsome
      .logError("Couldn't fetch media") @@ LogContext.originalId(id)
  }

  // Atomically allocate the next position slot for a newly inserted media.
  // Idempotent: re-running for an originalId already indexed is a no-op.
  private def assignNextPosition(originalId: OriginalId): IO[LMDBIssues, Unit] = {
    collections.originalIdByPosition.readWrite { ops =>
      ops.last().flatMap {
        case Some((maxPos, existingId)) if existingId == originalId => ZIO.unit
        case Some((maxPos, _))                                      => ops.index(maxPos + 1L, originalId)
        case None                                                   => ops.index(0L, originalId)
      }
    }
  }

  override def mediaMaxPosition(): IO[ServiceIssue, Option[Long]] = {
    collections.originalIdByPosition
      .last()
      .map(_.map(_._1))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get media max position : $err"))
  }

  override def mediaGetAt(position: Long): IO[ServiceIssue, Option[MediaTuple]] = {
    val lookup =
      collections.originalIdByPosition
        .fetch(position)
        .flatMap {
          case Some(originalId) => ZIO.some(originalId)
          case None             => collections.originalIdByPosition.next(position).map(_.map(_._2)) // gap from deletion: nearest higher slot
        }
    lookup
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch at $position media : $err"))
      .some
      .flatMap { originalId =>
        collections.medias
          .fetch(originalId)
          .mapError(err => Option(ServiceDatabaseIssue(s"Couldn't get media: $err")))
          .someOrFail(None)
          .flatMap(daoMediaToMediaTuple)
      }
      .unsome
      .logError("Couldn't fetch media at position") @@ LogContext.kv("position" -> position)
  }

  override def mediaUpdate(
    key: MediaAccessKey,
    updatedMedia: Media
  ): IO[ServiceIssue, Option[MediaTuple]] = {
    val originalId = key.toNative.originalId
    for {
      before  <- mediaGet(originalId)
      updated <- collections.medias
                   .update(originalId, _ => updatedMedia.transformInto[DaoMedia](using DaoMedia.transformer)) // to solve ambiguity with auto-derived transformer
                   .mapError(err => ServiceDatabaseIssue(s"Couldn't update media : $err"))
                   .flatMap(mayBeDaoMedia => ZIO.foreach(mayBeDaoMedia)(daoMedia => daoMedia2Media(daoMedia).map(key -> _)))
      _       <- ZIO.foreachDiscard(updated)(tuple => searchRepublish(tuple._2, before.map(_.media)))
    } yield updated
  }

  def mediaUpdate(
    id: OriginalId,
    updatedMedia: Media
  ): IO[ServiceIssue, Option[MediaTuple]] = {
    collections.medias
      .update(id, _ => updatedMedia.transformInto[DaoMedia](using DaoMedia.transformer)) // to solve ambiguity with auto-derived transformer
      .mapError(err => ServiceDatabaseIssue(s"Couldn't update media : $err"))
      .flatMap(mayBeDaoMedia => ZIO.foreach(mayBeDaoMedia)(daoMedia => daoMedia2Media(daoMedia).map(media => storedMediaAccessKey(daoMedia) -> media)))
  }

  // -------------------------------------------------------------------------------------------------------------------
  override def mediaNormalizedRead(key: MediaAccessKey): Stream[ServiceStreamIssue, Byte] = {
    val pathEffect: IO[ServiceStreamIssue, java.nio.file.Path] = for {
      mediaTuple <- mediaGet(key)
                      .mapError(err => ServiceStreamInternalIssue(s"Couldn't fetch media for key ${key.asString} : $err"))
                      .someOrFail(ServiceStreamInternalIssue(s"Couldn't find media for key : ${key.asString}"))
      onorm      <- originalNormalized(mediaTuple.media.original.id)
                      .mapError(err => ServiceStreamInternalIssue(s"Couldn't retrieve normalized info for original ${mediaTuple.media.original.id.asString} : $err"))
                      .someOrFail(ServiceStreamInternalIssue(s"Couldn't get normalized information for original : ${mediaTuple.media.original.id.asString}"))
      norm       <- ZIO
                      .fromOption(onorm.normalized)
                      .mapError(_ => ServiceStreamInternalIssue(s"Normalized image not available for original : ${mediaTuple.media.original.id.asString}"))
      path        = norm.path.path
    } yield path

    ZStream.unwrapScoped {
      pathEffect.map { path =>
        ZStream
          .fromInputStreamZIO(ZIO.attemptBlockingIO(new java.io.FileInputStream(path.toFile)))
          .mapError(th => ServiceStreamInternalIssue(s"Couldn't open/read normalized image file $path : $th"))
      }
    }
  }

  override def mediaOriginalRead(key: MediaAccessKey): Stream[ServiceStreamIssue, Byte] = {
    val pathEffect: IO[ServiceStreamIssue, java.nio.file.Path] = for {
      mediaTuple <- mediaGet(key)
                      .mapError(err => ServiceStreamInternalIssue(s"Couldn't fetch media for key ${key.asString} : $err"))
                      .someOrFail(ServiceStreamInternalIssue(s"Couldn't find media for key : ${key.asString}"))
    } yield mediaTuple.media.original.absoluteMediaPath

    ZStream.unwrapScoped {
      pathEffect.map { path =>
        ZStream
          .fromInputStreamZIO(ZIO.attemptBlockingIO(new java.io.FileInputStream(path.toFile)))
          .mapError(th => ServiceStreamInternalIssue(s"Couldn't open/read original image file $path : $th"))
      }
    }
  }

  override def mediaMiniatureRead(key: MediaAccessKey): Stream[ServiceStreamIssue, Byte] = {
    import fr.janalyse.sotohp.processor.MiniaturizeProcessor
    import fr.janalyse.sotohp.processor.config.MiniaturizerConfig

    ZStream.unwrapScoped {
      val streamEff: IO[ServiceStreamIssue, ZStream[Any, ServiceStreamIssue, Byte]] = (for {
        mediaTuple <- mediaGet(key)
                        .mapError(err => ServiceStreamInternalIssue(s"Couldn't fetch media for key ${key.asString} : $err"))
                        .someOrFail(ServiceStreamInternalIssue(s"Couldn't find media for key : ${key.asString}"))
        // ensure miniatures info is computed/stored (best effort)
        _          <- originalMiniatures(mediaTuple.media.original.id).either
        sizes      <- MiniaturizerConfig.config.map(_.referenceSizes).mapError(err => ServiceStreamInternalIssue(err.toString))
        size        = sizes.maxOption.getOrElse(256)
        path       <- MiniaturizeProcessor
                        .getOriginalMiniatureFilePath(mediaTuple.media.original, size)
                        .mapError(err => ServiceStreamInternalIssue(s"Couldn't compute miniature path: $err"))
        exists     <- ZIO.attempt(path.toFile.exists()).mapError(th => ServiceStreamInternalIssue(s"Couldn't check file existence $path : $th"))
        stream     <- if (exists) {
                        ZIO.succeed(
                          ZStream
                            .fromInputStreamZIO(ZIO.attemptBlockingIO(new java.io.FileInputStream(path.toFile)))
                            .mapError(th => ServiceStreamInternalIssue(s"Couldn't open/read miniature image file $path : $th"))
                        )
                      } else {
                        // fallback to normalized then original
                        ZIO.succeed(mediaNormalizedRead(key))
                      }
      } yield stream)

      streamEff.orElseSucceed(mediaOriginalRead(key))
    }
  }

  // -------------------------------------------------------------------------------------------------------------------
  def stateList(): Stream[ServiceStreamIssue, State]                             = {
    collections.states
      .stream()
      .map(daoState => daoState.transformInto[State])
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect states : $err"))
  }
  def stateGet(originalId: OriginalId): IO[ServiceIssue, Option[State]]          = {
    collections.states
      .fetch(originalId)
      .map(maybeDaoState => maybeDaoState.map(_.transformInto[State]))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch state : $err"))
  }
  def stateDelete(originalId: OriginalId): IO[ServiceIssue, Unit]                = {
    collections.states
      .delete(originalId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete state : $err"))
      .unit
  }
  def stateUpsert(originalId: OriginalId, state: State): IO[ServiceIssue, State] = {
    collections.states
      .upsert(originalId, _ => state.transformInto[DaoState])
      .mapError(err => ServiceDatabaseIssue(s"Couldn't create or update state : $err"))
      .as(state)
  }

  // -------------------------------------------------------------------------------------------------------------------

  def faceList(): Stream[ServiceStreamIssue, Face] = {
    collections.detectedFaces
      .stream()
      .map(daoFaceToFace)
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect medias : $err"))
  }

  def faceCount(): IO[ServiceIssue, Long] = {
    collections.detectedFaces
      .size()
      .mapError(err => ServiceDatabaseIssue(s"Couldn't count faces : $err"))
  }

  def faceGet(faceId: FaceId): IO[ServiceIssue, Option[Face]] = {
    collections.detectedFaces
      .fetch(faceId)
      .map(maybeDaoFace => maybeDaoFace.map(daoFaceToFace))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch face : $err"))
  }

  def faceExists(faceId: FaceId): IO[ServiceIssue, Boolean] = {
    collections.detectedFaces
      .contains(faceId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't check if face exists : $err"))
  }

  def faceDelete(faceId: FaceId): IO[ServiceIssue, Unit] = {
    for {
      face <- faceGet(faceId).some.orElseFail(ServiceUserIssue(s"Couldn't find face to delete : $faceId"))
      _    <- lmdb
                .readWrite { ops =>
                  val detectedFacesTX = collections.detectedFaces.lift(ops)
                  val faceFeaturesTX  = collections.faceFeatures.lift(ops)
                  val originalFacesTX = collections.originalFaces.lift(ops)
                  detectedFacesTX.delete(faceId) *>
                    faceFeaturesTX.delete(faceId) *>
                    originalFacesTX.update(
                      face.originalId,
                      previous => previous.copy(facesIds = previous.facesIds.filterNot(_ == faceId))
                    )
                }
                .mapError(err => ServiceInternalIssue(s"Couldn't delete face : $err"))
      // TODO the only risk is to get orphan face files if delete fails
      _    <- ZIO
                .attempt(face.path.path.toFile.delete())
                .mapError(th => ServiceInternalIssue(s"Couldn't delete face file : $th"))
    } yield ()
  }

  def faceCreate(faceId: Option[FaceId], originalId: OriginalId, box: BoundingBox): IO[ServiceIssue, Face] = {
    // TODO require transactions
    for {
      original            <- originalGet(originalId)
                               .someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
                               .logError("Couldn't find original") @@ LogContext.originalId(originalId)
      mediaTuple          <- mediaGet(originalId)
                               .mapError(err => ServiceInternalIssue(s"Couldn't get media for original : $err"))
      // The box was measured by the caller against the *displayed* image, which is rotated to the
      // effective (possibly user-customized) orientation - not just the original's EXIF orientation.
      rotation             = effectiveRotationDegrees(mediaTuple, original)
      facesProcessor      <- processors.faces
                               .mapError(err => ServiceInternalIssue(s"Unable to get original detected faces processor : $err"))
      builtFace           <- facesProcessor
                               .buildDetectedFace(original, box)
                               .mapError(err => ServiceInternalIssue(s"Couldn't build face : $err"))
      bufferedImage       <- facesProcessor
                               .getOriginalBufferedImage(original, rotation)
                               .mapError(err => ServiceInternalIssue(s"Couldn't get original image : $err"))
      _                   <- facesProcessor
                               .extractThenCacheFaceImageFromOriginal(builtFace, bufferedImage)
                               .mapError(err => ServiceInternalIssue(s"Couldn't extract face image : $err"))
      _                   <- collections.detectedFaces
                               .upsertOverwrite(builtFace.faceId, builtFace.into[DaoDetectedFace].transform)
                               .mapError(err => ServiceDatabaseIssue(s"Couldn't create face : $err"))
      originalFaces       <- originalFaces(original.id)
      updatedOriginalFaces = builtFace.faceId :: originalFaces.map(_.faces.map(_.faceId)).getOrElse(Nil)
      _                   <- originalFacesUpdate(originalId, updatedOriginalFaces)
      _                   <- faceFeaturesRefreshAfterEdit(originalId) // the new face needs its vector
    } yield builtFace
  }

  def faceUpdate(
    faceId: FaceId, // current face id
    face: Face      // may contain and updated id
  ): IO[ServiceIssue, Face] = {
    // Invariant enforced here rather than at each call site (confirm/identify API endpoints, CLI tools, ...) :
    // a face identified by a human keeps no inference bookkeeping.
    val updated = if (face.identifiedPersonId.isDefined) face.withoutInferredIdentification else face
    val persist =
      if (updated.faceId == faceId) {
        collections.detectedFaces
          .upsert(faceId, _ => updated.transformInto[DaoDetectedFace])
          .mapError(err => ServiceDatabaseIssue(s"Couldn't update face : $err"))
          .as(updated)
      } else {
        // TODO require transactions
        // id has been modified require delete record & then insert with the new access key
        // TODO dangerous operation in particular because no transaction to ensure coherency, making it uninterrruptible is not enough
        (collections.detectedFaces.delete(faceId).unit *> collections.detectedFaces.upsert(updated.faceId, _ => updated.transformInto[DaoDetectedFace])).uninterruptible
          .mapError(err => ServiceDatabaseIssue(s"Couldn't update face : $err"))
          .as(updated)
      }
    for {
      before <- faceGet(faceId)
      f      <- persist
      // `SaoMedia.identifiedPersons` is built from the *confirmed* `identifiedPersonId` only, so a
      // change limited to the inference bookkeeping (`inferredIdentifiedPersonId`, `inferredIgnore`,
      // ...) leaves the search document untouched. Skipping the re-publish there matters: batch
      // face inference calls this for tens of thousands of faces. Best-effort otherwise - a lookup
      // hiccup must not fail the edit.
      _      <- ZIO
                  .when(before.flatMap(_.identifiedPersonId) != f.identifiedPersonId) {
                    mediaGet(f.originalId)
                      .flatMap(t => ZIO.foreachDiscard(t)(tuple => searchRepublish(tuple.media, None)))
                      .catchAll(err => ZIO.logWarning("Search re-publish skipped") @@ LogContext.face(f.faceId) @@ LogContext.originalId(f.originalId) @@ LogContext.kv("error" -> err))
                  }
    } yield f
  }

  def faceRead(faceId: FaceId): Stream[ServiceStreamIssue, Byte] = {
    val pathEffect: IO[ServiceStreamIssue, java.nio.file.Path] = for {
      face <- faceGet(faceId)
                .mapError(err => ServiceStreamInternalIssue(s"Couldn't fetch face for id ${faceId.asString} : $err"))
                .someOrFail(ServiceStreamInternalIssue(s"Couldn't find face for id : ${faceId.asString}"))
      path  = face.path.path
    } yield path

    ZStream.unwrapScoped {
      pathEffect.map { path =>
        ZStream
          .fromInputStreamZIO(ZIO.attemptBlockingIO(new java.io.FileInputStream(path.toFile)))
          .mapError(th => ServiceStreamInternalIssue(s"Couldn't open/read normalized image file $path : $th"))
      }
    }
  }

  // -------------------------------------------------------------------------------------------------------------------

  def faceFeaturesList(): Stream[ServiceStreamIssue, FaceFeatures] = {
    collections.faceFeatures
      .stream()
      .map(_.transformInto[FaceFeatures])
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect face features : $err"))
  }

  def faceFeaturesGet(faceId: FaceId): IO[ServiceIssue, Option[FaceFeatures]] = {
    collections.faceFeatures
      .fetch(faceId)
      .map(_.map(_.transformInto[FaceFeatures]))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch face features : $err"))
  }

  override def faceFeaturesModel(): IO[ServiceIssue, Option[String]] =
    FaceFeaturesProcessor.configuredModelTag
      .mapError(err => ServiceInternalIssue(s"Couldn't get the configured face features model : $err"))

  override def faceFeaturesListCurrent(): Stream[ServiceStreamIssue, FaceFeatures] =
    ZStream
      .fromZIO(faceFeaturesModel().mapError(err => ServiceStreamInternalIssue(s"Couldn't get the configured face features model : $err")))
      .flatMap(current => faceFeaturesList().filter(_.model == current))

  override def faceFeaturesGetCurrent(faceId: FaceId): IO[ServiceIssue, Option[FaceFeatures]] =
    for {
      current  <- faceFeaturesModel()
      features <- faceFeaturesGet(faceId)
    } yield features.filter(_.model == current)

  override def faceFeaturesRecompute(originalId: OriginalId): IO[ServiceIssue, OriginalFaceFeatures] =
    computeFaceFeatures(originalId)

  override def originalFacesFeaturesStatus(originalId: OriginalId): IO[ServiceIssue, Option[(successful: Boolean, model: Option[String], timestamp: OffsetDateTime)]] =
    collections.originalFaceFeatures
      .fetch(originalId)
      .map(_.map(dao => (successful = dao.status.successful, model = dao.model, timestamp = dao.status.timestamp)))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't check face features status : $err"))

  // -------------------------------------------------------------------------------------------------------------------
  // Whole-image feature vectors (embeddings) - visual similarity search + clustering.

  def daoMediaFeaturesToMediaFeatures(input: DaoOriginalMediaFeatures): IO[ServiceIssue, OriginalMediaFeatures] = {
    for {
      original     <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      storedVector <- mediaFeaturesGet(input.originalId)
      result        = input
                        .into[OriginalMediaFeatures]
                        .withFieldConst(_.original, original)
                        .withFieldConst(_.features, storedVector)
                        .transform
    } yield result
  }

  /** The frame this media is meant to be seen in, and the one every stored geometry and every
    * derived vector must therefore use : the user's override wins over the camera's EXIF value.
    */
  private def effectiveRotationDegrees(mediaTuple: Option[MediaTuple], original: Original): Int =
    mediaTuple
      .flatMap(_.media.orientation)
      .orElse(original.orientation)
      .map(_.rotationDegrees)
      .getOrElse(0)

  /** What is left to rotate on top of a rendition baked by `NormalizeProcessor`, which applies the
    * original's EXIF orientation only. 0 unless the user overrode the orientation.
    */
  private def normalizedExtraRotationDegrees(mediaTuple: Option[MediaTuple], original: Original): Int = {
    val baked = original.orientation.map(_.rotationDegrees).getOrElse(0)
    ((effectiveRotationDegrees(mediaTuple, original) - baked) % 360 + 360) % 360
  }

  def computeMediaFeatures(originalId: OriginalId): IO[ServiceIssue, OriginalMediaFeatures] = {
    // TODO transaction required
    val logic = for {
      original   <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      mediaTuple <- mediaGet(originalId).mapError(err => ServiceInternalIssue(s"Couldn't get media for original : $err"))
      // The embedding has to describe the photo the way it is meant to be seen - the model is not
      // rotation invariant, so a media the user turned by hand would otherwise be matched and
      // clustered on its sideways framing.
      extraRotation = normalizedExtraRotationDegrees(mediaTuple, original)
      processor <- processors.mediaFeatures
                     .mapError(err => ServiceInternalIssue(s"Unable to get media features processor : $err"))
      computed  <- processor
                     .extractMediaFeatures(original, extraRotation)
                     .mapError(fltmiaIssue("media features"))
      _         <- ZIO.foreachDiscard(computed.features)(mediaFeatures =>
                     collections.mediaFeatures
                       .upsertOverwrite(originalId, mediaFeatures.into[DaoMediaFeatures].transform)
                       .mapError(err => ServiceDatabaseIssue(s"Unable to store computed media features : $err"))
                   )
      _         <- collections.originalMediaFeatures
                     .upsertOverwrite(originalId, computed.into[DaoOriginalMediaFeatures].transform)
                     .mapError(err => ServiceDatabaseIssue(s"Unable to store computed media features status : $err"))
    } yield computed
    logic.uninterruptible
  }

  /** The model the stored whole-image vectors must come from : the others are ignored, and recomputed. */
  private def mediaFeaturesModel: IO[ServiceIssue, Option[String]] =
    MediaFeaturesProcessor.configuredModelTag.mapError(err => ServiceInternalIssue(s"Couldn't get the configured media features model : $err"))

  override def originalMediaFeatures(originalId: OriginalId): IO[ServiceIssue, Option[OriginalMediaFeatures]] = {
    for {
      current <- mediaFeaturesModel
      stored  <- collections.originalMediaFeatures
                   .fetch(originalId)
                   .map(_.filter(_.model == current)) // computed by another model : done again
                   .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoMediaFeaturesToMediaFeatures))
                   .mapError(err => ServiceDatabaseIssue(s"Unable to fetch media features from database: $err"))
      result  <- computeMediaFeatures(originalId).when(stored.isEmpty)
    } yield stored.orElse(result)
  }

  override def mediaFeaturesRecompute(originalId: OriginalId): IO[ServiceIssue, OriginalMediaFeatures] =
    computeMediaFeatures(originalId)

  // -------------------------------------------------------------------------------------------------------------------
  // Auto description (image-to-text caption) - produced by a local Ollama vision model, opt-in.

  private def daoCaptionToCaption(input: DaoOriginalCaption): IO[ServiceIssue, OriginalCaption] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      result    = input
                    .into[OriginalCaption]
                    .withFieldConst(_.original, original)
                    .withFieldComputed(_.caption, _.text)
                    .transform
    } yield result
  }

  private def computeCaption(originalId: OriginalId): IO[ServiceIssue, OriginalCaption] = {
    val logic = for {
      original  <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      processor <- processors.caption
                     .mapError(err => ServiceInternalIssue(s"Unable to get caption processor : $err"))
      computed  <- processor
                     .caption(original)
                     .mapError {
                       case err: CaptionServiceUnavailableIssue => ServiceUnavailableIssue(s"Captioner unavailable : ${err.getMessage}")
                       case err                                 => ServiceInternalIssue(s"Unable to caption original : $err")
                     }
      // When the captioner is disabled we do not persist the (empty) result, so the step keeps
      // retrying for free once it is turned on. A real run - success or model failure - is stored.
      // An unreachable server fails above, so the previously stored record is left untouched.
      _         <- collections.captions
                     .upsertOverwrite(originalId, computed.into[DaoOriginalCaption].transform)
                     .mapError(err => ServiceDatabaseIssue(s"Unable to store computed caption : $err"))
                     .when(processor.enabled)
    } yield computed
    logic.uninterruptible
  }

  override def originalCaptionStatus(originalId: OriginalId): IO[ServiceIssue, Option[(successful: Boolean, timestamp: OffsetDateTime)]] = {
    collections.captions
      .fetch(originalId)
      .map(_.map(dao => (successful = dao.status.successful, timestamp = dao.status.timestamp)))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't check caption status : $err"))
  }

  override def originalCaptionGet(originalId: OriginalId): IO[ServiceIssue, Option[OriginalCaption]] = {
    collections.captions
      .fetch(originalId)
      .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoCaptionToCaption))
      .mapError(err => ServiceDatabaseIssue(s"Unable to fetch caption from database: $err"))
  }

  override def originalCaption(originalId: OriginalId): IO[ServiceIssue, Option[OriginalCaption]] = {
    for {
      // A stored record - successful or not - means this photo has already been through the model,
      // so it is left alone; `originalCaptionRecompute` is the way to try again. Nothing is stored
      // while the captioner is disabled, so those photos are still picked up once it is enabled.
      stored <- originalCaptionGet(originalId)
      result <- computeCaption(originalId).when(stored.isEmpty)
    } yield result.orElse(stored)
  }

  override def originalCaptionRecompute(originalId: OriginalId): IO[ServiceIssue, OriginalCaption] =
    computeCaption(originalId)

  override def mediaCaptionGet(originalId: OriginalId): IO[ServiceIssue, Option[String]] = {
    collections.captions
      .fetch(originalId)
      .map(_.flatMap(_.text))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch caption : $err"))
  }

  // -------------------------------------------------------------------------------------------------------------------
  // Textual place (town / region / country) deduced from the effective location - offline reverse-geocoding.

  /** Reverse-geocodes the media's effective location and stores the result as `deductedPlace`
    * (overwriting whatever was there). Yields `None` when the media has no usable location.
    */
  private def computePlace(originalId: OriginalId): IO[ServiceIssue, Option[Place]] = {
    val logic = for {
      mediaTuple <- mediaGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      media       = mediaTuple.media
      resolved   <- media.location match {
                      case None      => ZIO.none
                      case Some(loc) =>
                        processors.geoPlace
                          .flatMap(_.resolve(loc.latitude.doubleValue, loc.longitude.doubleValue))
                          .mapError(err => ServiceInternalIssue(s"Unable to reverse-geocode : $err"))
                    }
      _          <- mediaUpdate(originalId, media.copy(deductedPlace = resolved)).when(resolved != media.deductedPlace)
    } yield resolved
    logic.uninterruptible
  }

  override def placeResolve(originalId: OriginalId): IO[ServiceIssue, Option[Place]] = {
    for {
      mediaTuple <- mediaGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      media       = mediaTuple.media
      result     <- if (media.userDefinedPlace.isDefined || media.deductedPlace.isDefined) ZIO.succeed(media.place)
                    else computePlace(originalId)
    } yield result
  }

  override def placeRecompute(originalId: OriginalId): IO[ServiceIssue, Option[Place]] =
    computePlace(originalId)

  /** The whole-image vectors of the configured model, the only ones comparable with each other. */
  def mediaFeaturesList(): Stream[ServiceStreamIssue, MediaFeatures] = {
    ZStream
      .fromZIO(mediaFeaturesModel.mapError(err => ServiceStreamInternalIssue(s"Couldn't get the configured media features model : $err")))
      .flatMap(current =>
        collections.mediaFeatures
          .stream()
          .filter(_.model == current)
          .map(_.transformInto[MediaFeatures])
          .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect media features : $err"))
      )
  }

  /** The whole-image vector of a photo, when the configured model computed it. */
  def mediaFeaturesGet(originalId: OriginalId): IO[ServiceIssue, Option[MediaFeatures]] = {
    for {
      current <- mediaFeaturesModel
      stored  <- collections.mediaFeatures
                   .fetch(originalId)
                   .map(_.filter(_.model == current).map(_.transformInto[MediaFeatures]))
                   .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch media features : $err"))
    } yield stored
  }

  override def mediaSimilar(originalId: OriginalId, count: Int): IO[ServiceIssue, List[(OriginalId, Double)]] = {
    for {
      queryFeatures <- mediaFeaturesGet(originalId)
                         .someOrFail(ServiceUserIssue(s"No media features computed for original : $originalId"))
      query          = queryFeatures.features
      ranked        <- mediaFeaturesList()
                         .filterNot(_.originalId == originalId)
                         .map(candidate => candidate.originalId -> (1d - VectorMetric.Cosine.distance(query, candidate.features)))
                         .runCollect
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't scan media features : $err"))
      best           = ranked.toList.sortBy(-_._2).take(count.max(0))
    } yield best
  }

  // -------------------------------------------------------------------------------------------------------------------
  // Visual-similarity clusters - rebuilt wholesale by the `MediaFeaturesClustering` CLI.

  override def mediaClustersReplace(assignments: Iterable[(OriginalId, Int)]): IO[ServiceIssue, Unit] = {
    val logic = for {
      _ <- collections.mediaClusters.clear()
      _ <- ZIO.foreachDiscard(assignments) { (originalId, clusterId) =>
             collections.mediaClusters.upsertOverwrite(originalId, DaoMediaCluster(originalId, clusterId))
           }
    } yield ()
    logic
      .mapError(err => ServiceDatabaseIssue(s"Couldn't replace media clusters : $err"))
      .uninterruptible
  }

  override def mediaClusterOf(originalId: OriginalId): IO[ServiceIssue, Option[Int]] = {
    collections.mediaClusters
      .fetch(originalId)
      .map(_.map(_.clusterId))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch media cluster : $err"))
  }

  override def mediaClusterList(): IO[ServiceIssue, List[(Int, Long)]] = {
    collections.mediaClusters
      .stream()
      .runFold(Map.empty[Int, Long])((acc, cluster) => acc.updated(cluster.clusterId, acc.getOrElse(cluster.clusterId, 0L) + 1L))
      .map(_.toList.filter((clusterId, _) => clusterId >= 0).sortBy((_, size) => -size))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't list media clusters : $err"))
  }

  override def mediaClusterMembers(clusterId: Int): Stream[ServiceStreamIssue, MediaTuple] = {
    collections.originalIdByClusterId
      .indexed(clusterId)
      .mapZIO((_, originalId) => mediaGet(originalId))
      .collect { case Some(tuple) => tuple }
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect cluster $clusterId members : $err"))
  }

  // -------------------------------------------------------------------------------------------------------------------
  // Visual-similarity face clusters - rebuilt wholesale by the `FaceFeaturesClustering` CLI.

  override def faceClustersReplace(assignments: Iterable[(FaceId, Int)]): IO[ServiceIssue, Unit] = {
    val logic = for {
      _ <- collections.faceClusters.clear()
      _ <- ZIO.foreachDiscard(assignments) { (faceId, clusterId) =>
             collections.faceClusters.upsertOverwrite(faceId, DaoFaceCluster(faceId, clusterId))
           }
    } yield ()
    logic
      .mapError(err => ServiceDatabaseIssue(s"Couldn't replace face clusters : $err"))
      .uninterruptible
  }

  override def faceClusterOf(faceId: FaceId): IO[ServiceIssue, Option[Int]] = {
    collections.faceClusters
      .fetch(faceId)
      .map(_.map(_.clusterId))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch face cluster : $err"))
  }

  override def faceClusterList(): IO[ServiceIssue, List[(Int, Long)]] = {
    collections.faceClusters
      .stream()
      .runFold(Map.empty[Int, Long])((acc, cluster) => acc.updated(cluster.clusterId, acc.getOrElse(cluster.clusterId, 0L) + 1L))
      .map(_.toList.filter((clusterId, _) => clusterId >= 0).sortBy((_, size) => -size))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't list face clusters : $err"))
  }

  override def faceClusterMembers(clusterId: Int): Stream[ServiceStreamIssue, Face] = {
    collections.faceIdByClusterId
      .indexed(clusterId)
      .mapZIO((_, faceId) => faceGet(faceId))
      .collect { case Some(face) => face }
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect face cluster $clusterId members : $err"))
  }

  // -------------------------------------------------------------------------------------------------------------------

  def personList(): Stream[ServiceStreamIssue, Person] = {
    collections.persons
      .stream()
      .map(daoPerson => daoPerson.transformInto[Person])
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect persons : $err"))
  }

  def personCount(): IO[ServiceIssue, Long] = {
    collections.persons
      .size()
      .mapError(err => ServiceDatabaseIssue(s"Couldn't count persons : $err"))
  }

  def personGet(personId: PersonId): IO[ServiceIssue, Option[Person]] = {
    collections.persons
      .fetch(personId)
      .map(_.map(_.transformInto[Person]))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch person : $err"))
  }

  def personExists(personId: PersonId): IO[ServiceIssue, Boolean] = {
    collections.persons
      .contains(personId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't check if person exists : $err"))
  }

  def personDelete(personId: PersonId): IO[ServiceIssue, Unit] = {
    for {
      facesToUpdate <- collections.detectedFaces
                         .stream()
                         .filter(df => df.identifiedPersonId.contains(personId) || df.inferredIdentifiedPersonId.contains(personId))
                         .map(df =>
                           df.copy(
                             identifiedPersonId = df.identifiedPersonId.filterNot(_ == personId),
                             inferredIdentifiedPersonId = df.inferredIdentifiedPersonId.filterNot(_ == personId)
                           )
                         )
                         .runCollect
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't collect faces for person $personId : $err"))
      _             <- ZIO.foreachDiscard(facesToUpdate)(df =>
                         collections.detectedFaces
                           .upsertOverwrite(df.faceId, df)
                           .mapError(err => ServiceDatabaseIssue(s"Couldn't update face ${df.faceId} : $err"))
                       )
      _             <- collections.persons
                         .delete(personId)
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't delete person : $err"))
    } yield ()
  }

  def personCreate(
    id: Option[PersonId],
    firstName: FirstName,
    lastName: LastName,
    birthName: Option[BirthName],
    birthDate: Option[BirthDate],
    email: Option[PersonEmail],
    description: Option[PersonDescription]
  ): IO[ServiceIssue, Person] = {
    for {
      personId <- id.map(ZIO.succeed).getOrElse(ZIO.succeed(PersonId(ULID.newULID)))
      person    = Person(personId, firstName = firstName, lastName = lastName, birthName = birthName, birthDate = birthDate, email = email, description = description, chosenFaceId = None)
      _        <- collections.persons
                    .upsertOverwrite(personId, person.into[DaoPerson].transform)
                    .mapError(err => ServiceDatabaseIssue(s"Couldn't create person : $err"))
    } yield person
  }

  def personUpdate(
    personId: PersonId,
    firstName: FirstName,
    lastName: LastName,
    birthName: Option[BirthName],
    birthDate: Option[BirthDate],
    email: Option[PersonEmail],
    description: Option[PersonDescription],
    chosenFaceId: Option[FaceId]
  ): IO[ServiceIssue, Option[Person]] = {
    for {
      maybeDaoPerson <- collections.persons
                          .update(
                            personId,
                            _.copy(
                              firstName = firstName,
                              lastName = lastName,
                              birthName = birthName,
                              birthDate = birthDate,
                              email = email,
                              description = description,
                              chosenFaceId = chosenFaceId
                            )
                          )
                          .mapError(err => ServiceDatabaseIssue(s"Couldn't update owner : $err"))
    } yield maybeDaoPerson.map(_.transformInto[Person])
  }

  def personFaceList(personId: PersonId): Stream[ServiceStreamIssue, Face] = {
    collections.faceIdByPersonId
      .indexed(personId)
      .mapZIO { case (personId, (timestamp, faceId)) => collections.detectedFaces.fetch(faceId) }
      .filter(_.isDefined)
      .map(found => daoFaceToFace(found.get))
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect faces for person $personId : $err"))
  }

  // -------------------------------------------------------------------------------------------------------------------
  def daoClassificationsToClassifications(input: DaoOriginalClassifications): IO[ServiceIssue, OriginalClassifications] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      result    = input
                    .into[OriginalClassifications]
                    .withFieldConst(_.original, original)
                    .transform
    } yield result
  }

  /** The ImageNet classes stored for a photo by DJL's ResNet-101, before its removal : kept and shown, no longer
    * computed (the zero-shot classification of fltmia, `POST /api/classify`, may take over one day).
    */
  override def originalClassifications(originalId: OriginalId): IO[ServiceIssue, Option[OriginalClassifications]] =
    collections.classifications
      .fetch(originalId)
      .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoClassificationsToClassifications))
      .mapError(err => ServiceDatabaseIssue(s"Unable to fetch classification from database: $err"))

  /** A failure of fltmia itself, told apart so that a synchronization stops asking a server that is down. */
  private def fltmiaIssue(what: String)(err: Any): ServiceIssue = err match {
    case unavailable: FltmiaUnavailableIssue => ServiceUnavailableIssue(s"fltmia unavailable : ${unavailable.getMessage}")
    case other                               => ServiceInternalIssue(s"Unable to extract $what : $other")
  }

  // -------------------------------------------------------------------------------------------------------------------

  def daoFacesToFaces(input: DaoOriginalFaces): IO[ServiceIssue, OriginalFaces] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      faces    <- ZIO.foreach(input.facesIds)(faceId => faceGet(faceId))
      result    = input
                    .into[OriginalFaces]
                    .withFieldConst(_.original, original)
                    .withFieldConst(_.faces, faces.flatten)
                    .transform
    } yield result
  }

  def computeFaces(originalId: OriginalId): IO[ServiceIssue, OriginalFaces] = {
    // TODO transaction required
    val logic = for {
      original  <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      processor <- processors.faces
                     .mapError(err => ServiceInternalIssue(s"Unable to get original detected faces processor : $err"))
      computed  <- processor
                     .extractFaces(original)
                     .mapError(fltmiaIssue("original detected faces"))
      _         <- collections.originalFaces
                     .upsertOverwrite(originalId, computed.into[DaoOriginalFaces].transform)
                     .mapError(err => ServiceDatabaseIssue(s"Unable to store computed faces : $err"))
      _         <- ZIO.foreachDiscard(computed.faces)(face =>
                     collections.detectedFaces
                       .upsertOverwrite(face.faceId, face.into[DaoDetectedFace].transform)
                       .mapError(err => ServiceDatabaseIssue(s"Unable to store computed detected face : $err"))
                   )
    } yield computed
    logic.uninterruptible
  }

  override def originalFaces(originalId: OriginalId): IO[ServiceIssue, Option[OriginalFaces]] = {
    for {
      stored <- collections.originalFaces
                  .fetch(originalId)
                  .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoFacesToFaces))
                  .mapError(err => ServiceDatabaseIssue(s"Unable to fetch faces from database: $err"))
      // .tap(stored => Console.printLine(s"Stored : $stored").orDie)
      result <- computeFaces(originalId).when(stored.isEmpty)
    } yield stored.orElse(result)
  }

  def computeFaceFeatures(originalId: OriginalId): IO[ServiceIssue, OriginalFaceFeatures] = {
    // TODO transaction required
    val logic = for {
      originalFaces <- originalFaces(originalId)
                         .someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      processor     <- processors.faceFeatures
                         .mapError(err => ServiceInternalIssue(s"Unable to get original detected faces features processor : $err"))
      mediaTuple    <- mediaGet(originalId).mapError(err => ServiceInternalIssue(s"Couldn't get media for original : $err"))
      // Stored boxes are expressed in the media's effective frame. The processor's own image loading
      // only knows the original's EXIF orientation, so a media the user turned by hand gets the image
      // at its effective rotation handed over instead - otherwise the boxes would cut the wrong pixels.
      extraRotation  = normalizedExtraRotationDegrees(mediaTuple, originalFaces.original)
      computed      <- (if (extraRotation == 0) processor.extractFaceFeatures(originalFaces)
                        else
                          processors.faces
                            .mapError(err => ServiceInternalIssue(s"Unable to get faces processor : $err"))
                            .flatMap(_.getOriginalBufferedImage(originalFaces.original, effectiveRotationDegrees(mediaTuple, originalFaces.original)))
                            .flatMap(rotatedImage => processor.extractFaceFeatures(originalFaces, rotatedImage)))
                         .mapError {
                           case err: FaceFeaturesServiceUnavailableIssue => ServiceUnavailableIssue(s"Face features server unavailable : ${err.getMessage}")
                           case err                                      => ServiceInternalIssue(s"Unable to extract original detected faces features : $err")
                         }
      // An unreachable server fails above, so the previously stored record is left untouched.
      _             <- ZIO.foreachDiscard(computed.features)(face =>
                         collections.faceFeatures
                           .upsertOverwrite(face.faceId, face.into[DaoFaceFeatures].transform)
                           .mapError(err => ServiceDatabaseIssue(s"Unable to store computed detected face : $err"))
                       )
      _             <- collections.originalFaceFeatures
                         .upsertOverwrite(
                           originalId,
                           computed
                             .into[DaoOriginalFaceFeatures]
                             .withFieldComputed(_.originalId, _.original.id)
                             .transform
                         )
                         .mapError(err => ServiceDatabaseIssue(s"Unable to store computed faces : $err"))
      _             <- ZIO.logInfo("Face features computed")
                         @@ LogContext.original(computed.original)
                         @@ LogContext.kv("facesFeaturesCount" -> computed.features.size, "model" -> computed.model.getOrElse("none"))
    } yield computed
    logic.uninterruptible @@ LogContext.originalId(originalId)
  }

  def daoFacesFeaturesToFacesFeatures(input: DaoOriginalFaceFeatures): IO[ServiceIssue, OriginalFaceFeatures] = {
    for {
      original      <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      originalFaces <- originalFaces(original.id).map(_.map(_.faces).getOrElse(Nil))
      facesFeatures <- ZIO.foreach(originalFaces)(face => faceFeaturesGet(face.faceId))
      result         = input
                         .into[OriginalFaceFeatures]
                         .withFieldConst(_.original, original)
                         .withFieldConst(_.features, facesFeatures.flatten)
                         .transform
    } yield result
  }

  private def originalFacesFeaturesGet(originalId: OriginalId): IO[ServiceIssue, Option[OriginalFaceFeatures]] =
    collections.originalFaceFeatures
      .fetch(originalId)
      .flatMap(gotten => ZIO.foreach(gotten)(daoFacesFeaturesToFacesFeatures))
      .mapError(err => ServiceDatabaseIssue(s"Unable to fetch faces from database: $err"))

  override def originalFacesFeatures(originalId: OriginalId): IO[ServiceIssue, Option[OriginalFaceFeatures]] = {
    for {
      // A stored record - successful or not - means this photo has already been through the model.
      // Some faces may legitimately carry no vector (too small, no face found by the server), so the
      // record is not compared against the detected faces : that would re-embed such photos on every
      // call. `faceFeaturesRecompute` (or the ComputeFaceFeatures CLI) is the way to try again.
      stored <- originalFacesFeaturesGet(originalId)
      result <- computeFaceFeatures(originalId).when(stored.isEmpty)
    } yield result.orElse(stored)
  }

  /** Re-embeds an original's faces after they were edited by hand. The edit itself is already
    * stored, so an unusable embedding server must not fail it : the stored status is flipped to
    * unsuccessful instead, so that the ComputeFaceFeatures CLI picks the original up later.
    */
  private def faceFeaturesRefreshAfterEdit(originalId: OriginalId): IO[ServiceIssue, Unit] =
    computeFaceFeatures(originalId).unit.catchSome { case err: ServiceUnavailableIssue =>
      (ZIO.logWarning("Face features left to recompute later") @@ LogContext.originalId(originalId) @@ LogContext.kv("error" -> err.getMessage)) *>
        collections.originalFaceFeatures
          .update(originalId, previous => previous.copy(status = previous.status.copy(successful = false)))
          .mapError(err => ServiceDatabaseIssue(s"Unable to flag face features for recompute : $err"))
          .unit
    }

  override def facesDetectPreview(originalId: OriginalId, rotationDegrees: Int): IO[ServiceIssue, List[BoundingBox]] = {
    for {
      original       <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      facesProcessor <- processors.faces
                          .mapError(err => ServiceInternalIssue(s"Unable to get faces processor : $err"))
      rotatedImage   <- facesProcessor
                          .getOriginalBufferedImage(original, rotationDegrees)
                          .mapError(err => ServiceInternalIssue(s"Couldn't rotate original image : $err"))
      detected       <- facesProcessor
                          .detectBoundingBoxes(original, rotatedImage)
                          .mapError(err => ServiceInternalIssue(s"Unable to detect faces : $err"))
    } yield detected
  }

  /** Rewrites every face of an original against `toRotationDegrees` : boxes turned by
    * `quarterTurnsClockWise`, cached crops re-cut from the image at that rotation, features
    * recomputed on the new crops. Nothing is deleted or re-detected, so faceId,
    * identifiedPersonId, inferred* and manually-added faces all survive untouched.
    *
    * `quarterTurnsClockWise = 0` is a meaningful call and not a no-op : it leaves the boxes exactly
    * as they are and only re-cuts the crops (and their features) at the given rotation - the repair
    * for crops that were written against a different rotation than the box they belong to.
    */
  private def facesRewrite(
    originalId: OriginalId,
    quarterTurnsClockWise: Int,
    toRotationDegrees: Int
  ): IO[ServiceIssue, Option[OriginalFaceFeatures]] = {
    val logic = for {
      original          <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      existingFaces     <- originalFaces(originalId).map(_.map(_.faces).getOrElse(Nil))
      result            <- if (existingFaces.isEmpty) ZIO.none
                            else {
                              for {
                                now               <- Clock.currentDateTime
                                facesProcessor    <- processors.faces
                                                       .mapError(err => ServiceInternalIssue(s"Unable to get faces processor : $err"))
                                featuresProcessor <- processors.faceFeatures
                                                       .mapError(err => ServiceInternalIssue(s"Unable to get face features processor : $err"))
                                rotatedImage      <- facesProcessor
                                                       .getOriginalBufferedImage(original, toRotationDegrees)
                                                       .mapError(err => ServiceInternalIssue(s"Couldn't rotate original image : $err"))
                                // Exact geometric remap - keeps faceId, identifiedPersonId, inferred*, everything but the box.
                                remapped           = existingFaces.map(face => face.copy(box = face.box.rotatedClockwise90(quarterTurnsClockWise)))
                                // Re-crop each cached face thumbnail from the newly-rotated image at its new box.
                                _                 <- ZIO
                                                       .foreachDiscard(remapped)(face => facesProcessor.extractThenCacheFaceImageFromOriginal(face, rotatedImage))
                                                       .mapError(err => ServiceInternalIssue(s"Unable to re-crop remapped face image : $err"))
                                _                 <- ZIO.foreachDiscard(remapped) { face =>
                                                       collections.detectedFaces
                                                         .upsertOverwrite(face.faceId, face.into[DaoDetectedFace].transform)
                                                         .mapError(err => ServiceDatabaseIssue(s"Unable to store remapped face : $err"))
                                                     }
                                remappedOriginal   = OriginalFaces(original, ProcessedStatus(successful = true, timestamp = now), remapped)
                                _                 <- collections.originalFaces
                                                       .upsertOverwrite(originalId, remappedOriginal.into[DaoOriginalFaces].transform)
                                                       .mapError(err => ServiceDatabaseIssue(s"Unable to store remapped faces : $err"))
                                // The face thumbnails changed pixels (they're now upright), so features must be recomputed -
                                // this does not touch identifiedPersonId, which lives on the Face record above, untouched.
                                computed          <- featuresProcessor
                                                       .extractFaceFeatures(remappedOriginal, rotatedImage)
                                                       // The stored vectors describe the crops as they were before the turn : with the
                                                       // server down, record the step as failed so the ComputeFaceFeatures CLI redoes it,
                                                       // rather than failing the rotation which is already stored.
                                                       .catchSome { case err: FaceFeaturesServiceUnavailableIssue =>
                                                         (ZIO.logWarning("Face features left to recompute later") @@ LogContext.original(original) @@ LogContext.kv("error" -> err.getMessage))
                                                           .as(OriginalFaceFeatures(original, ProcessedStatus(successful = false, timestamp = now), Nil, featuresProcessor.modelTag))
                                                       }
                                                       .mapError(err => ServiceInternalIssue(s"Unable to extract remapped faces features : $err"))
                                _                 <- ZIO.foreachDiscard(computed.features) { face =>
                                                       collections.faceFeatures
                                                         .upsertOverwrite(face.faceId, face.into[DaoFaceFeatures].transform)
                                                         .mapError(err => ServiceDatabaseIssue(s"Unable to store computed face features : $err"))
                                                     }
                                _                 <- collections.originalFaceFeatures
                                                       .upsertOverwrite(
                                                         originalId,
                                                         computed
                                                           .into[DaoOriginalFaceFeatures]
                                                           .withFieldComputed(_.originalId, _.original.id)
                                                           .transform
                                                       )
                                                       .mapError(err => ServiceDatabaseIssue(s"Unable to store computed faces : $err"))
                              } yield Some(computed)
                            }
    } yield result
    logic.uninterruptible
  }

  override def facesRemapForRotation(originalId: OriginalId, fromRotationDegrees: Int, toRotationDegrees: Int): IO[ServiceIssue, Option[OriginalFaceFeatures]] = {
    val delta = ((toRotationDegrees - fromRotationDegrees) / 90) % 4
    // Nothing turned : boxes and crops are already expressed against `toRotationDegrees`.
    if (delta == 0) ZIO.none
    else facesRewrite(originalId, delta, toRotationDegrees)
  }

  override def facesRecropForEffectiveRotation(originalId: OriginalId): IO[ServiceIssue, Option[OriginalFaceFeatures]] = {
    for {
      original   <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      mediaTuple <- mediaGet(originalId).mapError(err => ServiceInternalIssue(s"Couldn't get media for original : $err"))
      rotation    = effectiveRotationDegrees(mediaTuple, original)
      result     <- facesRewrite(originalId, quarterTurnsClockWise = 0, toRotationDegrees = rotation)
    } yield result
  }

  // -------------------------------------------------------------------------------------------------------------------

  def daoDetectedObjectsToDetectedObjects(input: DaoOriginalDetectedObjects): IO[ServiceIssue, OriginalDetectedObjects] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      result    = input
                    .into[OriginalDetectedObjects]
                    .withFieldConst(_.original, original)
                    .transform
    } yield result
  }

  def computedDetectedObjects(originalId: OriginalId): IO[ServiceIssue, OriginalDetectedObjects] = {
    val logic = for {
      original  <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      processor <- processors.objects
                     .mapError(err => ServiceInternalIssue(s"Unable to get original detected objects processor : $err"))
      computed  <- processor
                     .extractObjects(original)
                     .mapError(fltmiaIssue("original detected objects"))
      _         <- collections.objects
                     .upsertOverwrite(originalId, computed.into[DaoOriginalDetectedObjects].transform)
                     .mapError(err => ServiceDatabaseIssue(s"Unable to store computed detected objects : $err"))
    } yield computed
    logic.uninterruptible
  }

  override def originalObjects(originalId: OriginalId): IO[ServiceIssue, Option[OriginalDetectedObjects]] = {
    for {
      stored <- collections.objects
                  .fetch(originalId)
                  .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoDetectedObjectsToDetectedObjects))
                  .mapError(err => ServiceDatabaseIssue(s"Unable to fetch objects from database: $err"))
      result <- computedDetectedObjects(originalId).when(stored.isEmpty)
    } yield stored.orElse(result)
  }

  // -------------------------------------------------------------------------------------------------------------------

  def daoNormalizedToNormalized(input: DaoOriginalNormalized): IO[ServiceIssue, OriginalNormalized] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      result    = input
                    .into[OriginalNormalized]
                    .withFieldConst(_.original, original)
                    .transform
    } yield result.copy(normalized =
      result.normalized.map(n => n.copy(path = NormalizedPath(MediaServiceLive.rebaseCachePath(cacheDirectory, n.path.path))))
    )
  }

  def computeNormalized(originalId: OriginalId): IO[ServiceIssue, OriginalNormalized] = {
    for {
      original <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      computed <- NormalizeProcessor
                    .normalize(original)
                    .mapError(err => ServiceInternalIssue(s"Unable to normalize original : $err"))
      _        <- collections.normalized
                    .upsertOverwrite(originalId, computed.into[DaoOriginalNormalized].transform)
                    .mapError(err => ServiceDatabaseIssue(s"Unable to store computed normalized original : $err"))
    } yield computed
  }

  override def originalNormalized(originalId: OriginalId): IO[ServiceIssue, Option[OriginalNormalized]] = {
    for {
      stored <- collections.normalized
                  .fetch(originalId)
                  .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoNormalizedToNormalized))
                  .mapError(err => ServiceDatabaseIssue(s"Unable to fetch normalized original from database: $err"))
      result <- computeNormalized(originalId).when(stored.isEmpty)
    } yield stored.orElse(result)
  }

  // -------------------------------------------------------------------------------------------------------------------
  def daoMiniaturesToMiniatures(input: DaoOriginalMiniatures): IO[ServiceIssue, OriginalMiniatures] = {
    for {
      original <- originalGet(input.originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : ${input.originalId}"))
      result    = input
                    .into[OriginalMiniatures]
                    .withFieldConst(_.original, original)
                    .transform
    } yield result
  }

  def computeMiniatures(originalId: OriginalId): IO[ServiceIssue, OriginalMiniatures] = {
    for {
      original <- originalGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find original : $originalId"))
      computed <- MiniaturizeProcessor
                    .miniaturize(original)
                    .mapError(err => ServiceInternalIssue(s"Unable to find original miniatures : $err"))
      _        <- collections.miniatures
                    .upsertOverwrite(originalId, computed.into[DaoOriginalMiniatures].transform)
                    .mapError(err => ServiceDatabaseIssue(s"Unable to store computed miniatures : $err"))
    } yield computed
  }

  override def originalMiniatures(originalId: OriginalId): IO[ServiceIssue, Option[OriginalMiniatures]] = {
    for {
      stored <- collections.miniatures
                  .fetch(originalId)
                  .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(daoMiniaturesToMiniatures))
                  .mapError(err => ServiceDatabaseIssue(s"Unable to fetch normalized original from database: $err"))
      result <- computeMiniatures(originalId).when(stored.isEmpty)
    } yield stored.orElse(result)
  }

  override def originalFacesUpdate(originalId: OriginalId, facesIds: List[FaceId]): IO[ServiceIssue, Unit] = {
    for {
      originalFacesDao <- collections.originalFaces
                            .update(originalId, previous => previous.copy(facesIds = facesIds))
                            .mapError(err => ServiceDatabaseIssue(s"Unable to update computed faces : $err"))
    } yield ()
  }

  // -------------------------------------------------------------------------------------------------------------------
  def daoOriginal2Original(daoOriginal: DaoOriginal): IO[ServiceIssue, Original] = {
    for {
      store   <- storeGet(daoOriginal.storeId).someOrFail(ServiceDatabaseIssue(s"Couldn't find store for original : ${daoOriginal.storeId}"))
      original = daoOriginal.into[Original].withFieldConst(_.store, store).transform
    } yield original
  }

  override def originalList(): Stream[ServiceStreamIssue, Original] = {
    collections.originals
      .stream()
      .mapZIO(daoOriginal2Original)
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect originals : $err"))
  }

  override def originalCount(): IO[ServiceIssue, Long] = for {
    count <- collections.originals
               .size()
               .mapError(err => ServiceDatabaseIssue(s"Couldn't count originals : $err"))
  } yield count

  override def originalGet(originalId: OriginalId): IO[ServiceIssue, Option[Original]] = for {
    maybeDaoOriginal <- collections.originals.fetch(originalId).mapError(err => ServiceDatabaseIssue(s"Couldn't fetch original : $err"))
    maybeOriginal    <- ZIO.foreach(maybeDaoOriginal)(daoOriginal2Original)
  } yield maybeOriginal

  override def originalExists(originalId: OriginalId): IO[ServiceIssue, Boolean] =
    collections.originals.contains(originalId).mapError(err => ServiceDatabaseIssue(s"Couldn't lookup original : $err"))

  override def originalDelete(originalId: OriginalId): IO[ServiceIssue, Unit] = {
    collections.originals
      .delete(originalId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete original : $err"))
      .unit
  }

  override def originalUpsert(providedOriginal: Original): IO[ServiceIssue, Original] = {
    collections.originals
      .upsert(providedOriginal.id, previous => providedOriginal.into[DaoOriginal].transform)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't create or update original : $err"))
      .as(providedOriginal)
  }

  // -------------------------------------------------------------------------------------------------------------------

  def daoBag2Bag(daoBag: DaoBag): IO[ServiceIssue, Bag] = {
    for {
      store <- storeGet(daoBag.attachment.storeId)
                 .someOrFail(ServiceDatabaseIssue(s"Couldn't find store for bag attachment : ${daoBag.attachment.storeId}"))
      attachment = BagAttachment(store, daoBag.attachment.bagMediaDirectory)
      bag        = daoBag
                     .into[Bag]
                     .withFieldConst(_.attachment, attachment)
                     .withFieldComputed(_.publishedOn, in => in.publishedOn.flatMap(uri => Try(java.net.URI(uri).toURL).toOption))
                     .transform
    } yield bag
  }

  override def bagList(): Stream[ServiceStreamIssue, Bag] = {
    collections.bags
      .stream()
      .mapZIO(daoBag2Bag)
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect bags : $err"))
  }

  override def bagGet(bagId: BagId): IO[ServiceIssue, Option[Bag]] = for {
    maybeDaoBag <- collections.bags.fetch(bagId).mapError(err => ServiceDatabaseIssue(s"Couldn't fetch bag : $err"))
    maybeBag    <- ZIO.foreach(maybeDaoBag)(daoBag2Bag)
  } yield maybeBag

  override def bagDelete(bagId: BagId): IO[ServiceIssue, Unit] = {
    for {
      maybeDaoBag <- collections.bags
                       .fetch(bagId)
                       .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch bag : $err"))
      _           <- ZIO.foreachDiscard(maybeDaoBag) { _ =>
                       for {
                         // Refuse delete if any media still references this bag
                         firstLinkedMedia <- collections.originalIdByBagId
                                               .indexed(bagId)
                                               .runHead
                                               .mapError(err => ServiceDatabaseIssue(s"Couldn't check bag links : $err"))
                         _                <- ZIO
                                               .fail(ServiceUserIssue(s"Bag ${bagId.asString} is still linked to one or more medias - unlink them first"))
                                               .when(firstLinkedMedia.isDefined)
                         _                <- collections.bags
                                               .delete(bagId)
                                               .mapError(err => ServiceDatabaseIssue(s"Couldn't delete bag : $err"))
                       } yield ()
                     }
    } yield ()
  }

  override def bagUpdate(
    bagId: BagId,
    name: BagName,
    description: Option[BagDescription],
    location: Option[Location],
    timestamp: Option[ShootDateTime],
    coverOriginalId: Option[OriginalId],
    publishedOn: Option[URL],
    keywords: Set[Keyword]
  ): IO[ServiceIssue, Option[Bag]] = {
    for {
      maybeDaoBag <- collections.bags
                       .update(
                         bagId,
                         _.copy(
                           name = name,
                           description = description,
                           location = location.transformInto[Option[DaoLocation]],
                           timestamp = timestamp,
                           originalId = coverOriginalId,
                           publishedOn = publishedOn.map(_.toString),
                           keywords = keywords
                         )
                       )
                       .mapError(err => ServiceDatabaseIssue(s"Couldn't update owner : $err"))
      bag         <- ZIO.foreach(maybeDaoBag)(daoBag2Bag)
    } yield bag

  }

  // -------------------------------------------------------------------------------------------------------------------

  private def daoPortfolio2Portfolio(daoPortfolio: DaoPortfolio, assets: List[Asset]): Portfolio =
    daoPortfolio
      .into[Portfolio]
      .withFieldConst(_.assets, assets)
      .transform

  // Assets ordered by the shoot date of their media, oldest first, each given that timestamp;
  // assets whose media is unknown are pushed to the end.
  private def sortAssetsByShootDate(daoAssets: List[DaoAsset]) =
    ZIO
      .foreach(daoAssets) { daoAsset =>
        collections.medias
          .fetch(daoAsset.originalId)
          .map(maybeDaoMedia => maybeDaoMedia.map(_.timestamp) -> daoAsset)
      }
      .map(
        _.sortBy((timestamp, _) => timestamp.map(_.toInstant.toEpochMilli).getOrElse(Long.MaxValue))
          .map((timestamp, daoAsset) => daoAsset.into[Asset].withFieldConst(_.timestamp, timestamp).transform)
      )

  // The stored asset an API asset designates: same photo and crop, the same description preferred.
  private def storedAsset(portfolioId: PortfolioId, asset: Asset): IO[ServiceIssue, Option[DaoAsset]] = {
    val wanted = asset.transformInto[DaoAsset]
    collections.portfolioAssets
      .fetch(portfolioId)
      .mapBoth(
        err => ServiceDatabaseIssue(s"Couldn't fetch portfolio assets : $err"),
        { stored =>
          val same = stored.filter(dao => dao.originalId == wanted.originalId && dao.selectedBox == wanted.selectedBox)
          same.find(_.description == wanted.description).orElse(same.headOption)
        }
      )
  }

  override def portfolioList(): Stream[ServiceStreamIssue, Portfolio] = {
    collections.portfolios
      .stream()
      .mapError(err => ServiceStreamInternalIssue(s"Couldn't collect portfolios : $err"))
      .mapZIO { daoPortfolio =>
        collections.portfolioAssets
          .fetch(daoPortfolio.id)
          .flatMap(sortAssetsByShootDate)
          .mapBoth(
            err => ServiceStreamInternalIssue(s"Couldn't fetch portfolio assets : $err"),
            assets => daoPortfolio2Portfolio(daoPortfolio, assets)
          )
      }
  }

  override def portfolioGet(portfolioId: PortfolioId): IO[ServiceIssue, Option[Portfolio]] = {
    for {
      maybeDao <- collections.portfolios
                    .fetch(portfolioId)
                    .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch portfolio : $err"))
      result   <- ZIO.foreach(maybeDao) { dao =>
                    collections.portfolioAssets
                      .fetch(portfolioId)
                      .flatMap(sortAssetsByShootDate)
                      .mapBoth(
                        err => ServiceDatabaseIssue(s"Couldn't fetch portfolio assets : $err"),
                        assets => daoPortfolio2Portfolio(dao, assets)
                      )
                  }
    } yield result
  }

  override def portfolioCreate(
    name: PortfolioName,
    description: Option[PortfolioDescription]
  ): IO[ServiceIssue, Portfolio] = {
    for {
      portfolioId <- Random.nextUUID.map(PortfolioId.apply)
      portfolio    = Portfolio(portfolioId, name, description, Nil)
      _           <- collections.portfolios
                       .upsert(portfolioId, _ => portfolio.transformInto[DaoPortfolio])
                       .mapError(err => ServiceDatabaseIssue(s"Couldn't create portfolio : $err"))
    } yield portfolio
  }

  override def portfolioUpdate(
    portfolioId: PortfolioId,
    name: PortfolioName,
    description: Option[PortfolioDescription]
  ): IO[ServiceIssue, Option[Portfolio]] = {
    for {
      maybeDao <- collections.portfolios
                    .update(
                      portfolioId,
                      _.copy(name = name, description = description)
                    )
                    .mapError(err => ServiceDatabaseIssue(s"Couldn't update portfolio : $err"))
      result   <- ZIO.foreach(maybeDao) { dao =>
                    collections.portfolioAssets
                      .fetch(portfolioId)
                      .flatMap(sortAssetsByShootDate)
                      .mapBoth(
                        err => ServiceDatabaseIssue(s"Couldn't fetch portfolio assets : $err"),
                        assets => daoPortfolio2Portfolio(dao, assets)
                      )
                  }
    } yield result
  }

  override def portfolioDelete(portfolioId: PortfolioId): IO[ServiceIssue, Unit] = {
    for {
      _ <- collections.portfolioAssets
             .deleteAll(portfolioId)
             .mapError(err => ServiceDatabaseIssue(s"Couldn't delete portfolio assets : $err"))
      _ <- collections.portfolios
             .delete(portfolioId)
             .mapError(err => ServiceDatabaseIssue(s"Couldn't delete portfolio : $err"))
    } yield ()
  }

  override def portfolioAssetAdd(
    portfolioId: PortfolioId,
    asset: Asset
  ): IO[ServiceIssue, Asset] = {
    for {
      _ <- collections.portfolios
             .fetch(portfolioId)
             .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch portfolio : $err"))
             .someOrFail(ServiceUserIssue(s"Portfolio not found : ${portfolioId.asString}"))
      now  <- Clock.currentDateTime
      added = asset.copy(addedAt = Some(now))
      _    <- collections.portfolioAssets
                .put(portfolioId, added.transformInto[DaoAsset])
                .mapError(err => ServiceDatabaseIssue(s"Couldn't add portfolio asset : $err"))
    } yield added
  }

  override def portfolioAssetUpdate(
    portfolioId: PortfolioId,
    oldAsset: Asset,
    newAsset: Asset
  ): IO[ServiceIssue, Option[Asset]] = {
    for {
      maybeOld <- storedAsset(portfolioId, oldAsset)
      removed  <- ZIO.foreach(maybeOld)(oldDao =>
                    collections.portfolioAssets
                      .delete(portfolioId, oldDao)
                      .mapError(err => ServiceDatabaseIssue(s"Couldn't remove old portfolio asset : $err"))
                  )
      // it keeps the time it joined the portfolio
      updated   = newAsset.copy(addedAt = maybeOld.flatMap(_.addedAt), timestamp = None)
      result   <- if (!removed.contains(true)) ZIO.succeed(Option.empty[Asset])
                  else collections.portfolioAssets
                         .put(portfolioId, updated.transformInto[DaoAsset])
                         .mapBoth(
                           err => ServiceDatabaseIssue(s"Couldn't put updated portfolio asset : $err"),
                           _ => Some(updated)
                         )
    } yield result
  }

  override def portfolioAssetRemove(
    portfolioId: PortfolioId,
    asset: Asset
  ): IO[ServiceIssue, Boolean] = {
    storedAsset(portfolioId, asset).flatMap {
      case None         => ZIO.succeed(false)
      case Some(stored) =>
        collections.portfolioAssets
          .delete(portfolioId, stored)
          .mapError(err => ServiceDatabaseIssue(s"Couldn't remove portfolio asset : $err"))
    }
  }

  // -------------------------------------------------------------------------------------------------------------------

  override def ownerList(): Stream[ServiceIssue, Owner] = {
    collections.owners
      .stream()
      .mapBoth(err => ServiceDatabaseIssue(s"Couldn't collect owners : $err"), daoOwner => daoOwner.transformInto[Owner])
  }

  override def ownerGet(ownerId: OwnerId): IO[ServiceIssue, Option[Owner]] = {
    collections.owners
      .fetch(ownerId)
      .mapBoth(err => ServiceDatabaseIssue(s"Couldn't fetch owner : $err"), maybeDaoOwner => maybeDaoOwner.map(_.transformInto[Owner]))
  }

  override def ownerDelete(ownerId: OwnerId): IO[ServiceIssue, Unit] = {
    collections.owners
      .delete(ownerId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete owner : $err"))
      .unit
  }

  override def ownerCreate(providedOwnerId: Option[OwnerId], firstName: FirstName, lastName: LastName, birthDate: Option[BirthDate]): IO[ServiceIssue, Owner] = {
    for {
      ownerId <- ZIO
                   .from(providedOwnerId)
                   .orElse(ZIO.attempt(OwnerId(ULID.newULID)))
                   .mapError(err => ServiceInternalIssue(s"Unable to create an owner identifier : $err"))
      owner    = Owner(ownerId, firstName, lastName, birthDate, None)
      _       <- collections.owners
                   .upsert(owner.id, _ => owner.transformInto[DaoOwner])
                   .mapError(err => ServiceDatabaseIssue(s"Couldn't create owner : $err"))
    } yield owner
  }

  override def ownerUpdate(
    ownerId: OwnerId,
    firstName: FirstName,
    lastName: LastName,
    birthDate: Option[BirthDate],
    coverOriginalId: Option[OriginalId]
  ): IO[ServiceIssue, Option[Owner]] = {
    for {
      maybeDaoOwner <- collections.owners
                         .update(
                           ownerId,
                           _.copy(
                             firstName = firstName,
                             lastName = lastName,
                             birthDate = birthDate,
                             originalId = coverOriginalId
                           )
                         )
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't update owner : $err"))
      maybeOwner     = maybeDaoOwner.map(_.transformInto[Owner])
    } yield maybeOwner
  }

  // -------------------------------------------------------------------------------------------------------------------

  override def storeList(): Stream[ServiceIssue, Store] = {
    collections.stores
      .stream()
      .map(daoStore => daoStore.transformInto[Store])
      .mapError(err => ServiceDatabaseIssue(s"Couldn't collect stores : $err"))
  }

  override def storeGet(storeId: StoreId): IO[ServiceIssue, Option[Store]] = {
    collections.stores
      .fetch(storeId)
      .mapBoth(err => ServiceDatabaseIssue(s"Couldn't fetch store : $err"), maybeDaoStore => maybeDaoStore.map(_.transformInto[Store]))
  }

  override def storeDelete(storeId: StoreId): IO[ServiceIssue, Unit] = {
    collections.stores
      .delete(storeId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete store : $err"))
      .unit
  }

  override def storeCreate(
    providedStoreId: Option[StoreId],
    name: Option[StoreName],
    ownerId: OwnerId,
    baseDirectory: BaseDirectoryPath,
    includeMask: Option[IncludeMask],
    ignoreMask: Option[IgnoreMask]
  ): IO[ServiceIssue, Store] = {
    for {
      storeId <- ZIO
                   .from(providedStoreId)
                   .orElse(ZIO.attempt(StoreId(UUID.randomUUID())))
                   .mapError(err => ServiceInternalIssue(s"Unable to create a store identifier : $err"))
      store    = Store(storeId, name, ownerId, baseDirectory, includeMask, ignoreMask)
      _       <- collections.stores
                   .upsert(store.id, _ => store.transformInto[DaoStore])
                   .mapError(err => ServiceDatabaseIssue(s"Couldn't create store : $err"))
    } yield store
  }

  override def storeUpdate(
    storeId: StoreId,
    name: Option[StoreName],
    baseDirectory: BaseDirectoryPath,
    includeMask: Option[IncludeMask],
    ignoreMask: Option[IgnoreMask]
  ): IO[ServiceIssue, Option[Store]] = {
    for {
      maybeDaoStore <- collections.stores
                         .update(
                           storeId,
                           _.copy(
                             name = name,
                             baseDirectory = baseDirectory,
                             includeMask = includeMask,
                             ignoreMask = ignoreMask
                           )
                         )
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't update store : $err"))
      maybeStore     = maybeDaoStore.map(_.transformInto[Store])
    } yield maybeStore
  }

  // -------------------------------------------------------------------------------------------------------------------

  private def originalAbsolutePath(original: Original): java.nio.file.Path =
    original.store.baseDirectory.path.resolve(original.mediaPath.path)

  private def originalFileExists(original: Original): UIO[Boolean] =
    ZIO.attemptBlocking(originalAbsolutePath(original).toFile.exists()).orElseSucceed(false)

  /** The originals of the scanned stores whose file is gone, by store and content hash : the
    * candidates for a moved file. A store whose base directory is itself missing (unmounted disk)
    * gives none, its files are not gone.
    */
  private def vanishedOriginalsBuild(stores: Chunk[Store]): IO[ServiceIssue, VanishedOriginals] =
    for {
      reachable <- ZIO.filter(stores)(store => ZIO.attemptBlocking(store.baseDirectory.path.toFile.isDirectory).orElseSucceed(false))
      storesById = reachable.map(store => store.id -> store).toMap
      vanished  <- collections.originals
                     .stream()
                     .mapError(err => ServiceDatabaseIssue(s"Couldn't stream originals : $err"))
                     .collect { case dao if storesById.contains(dao.storeId) => dao -> storesById(dao.storeId) }
                     .filterZIO((dao, store) => ZIO.attemptBlocking(!store.baseDirectory.path.resolve(dao.mediaPath.path).toFile.exists()).orElseSucceed(false))
                     .mapZIO((dao, _) =>
                       collections.states
                         .fetch(dao.id)
                         .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch state : $err"))
                         .map(_.flatMap(_.originalHash).map(hash => (dao.storeId, hash) -> VanishedOriginal(dao.id, dao.mediaPath)))
                     )
                     .collectSome
                     .runFold(Map.empty: VanishedOriginals) { case (acc, (key, found)) => acc.updated(key, found :: acc.getOrElse(key, Nil)) }
      _         <- ZIO.logInfo("Vanished originals looked up") @@ LogContext.kv("count" -> vanished.values.map(_.size).sum)
    } yield vanished

  private def vanishedForget(vanished: Ref.Synchronized[Option[VanishedOriginals]], originalId: OriginalId): UIO[Unit] =
    vanished.update(_.map(_.view.mapValues(_.filterNot(_.originalId == originalId)).filter((_, candidates) => candidates.nonEmpty).toMap))

  /** The vanished original the scanned file is a copy of, removed from the candidates so another
    * copy of the same content is not taken for it too. The vanished originals are only looked up
    * once per run, when the first unknown file shows up, and the file is only hashed when there is
    * one to find in its store.
    */
  private def vanishedClaim(vanished: Ref.Synchronized[Option[VanishedOriginals]], stores: Chunk[Store], scanned: Original): IO[ServiceIssue, Option[VanishedOriginal]] =
    for {
      index   <- vanished.updateSomeAndGetZIO { case None => vanishedOriginalsBuild(stores).map(Some(_)) }.map(_.getOrElse(Map.empty))
      hash    <- if (!index.keys.exists((storeId, _) => storeId == scanned.store.id)) ZIO.none
                 else ZIO.attemptBlocking(HashOperations.fileDigest(originalAbsolutePath(scanned)).toOption.map(OriginalHash.apply)).orElseSucceed(None)
      claimed <- ZIO.foreach(hash)(hash =>
                   vanished.modify { current =>
                     val key        = (scanned.store.id, hash)
                     val candidates = current.flatMap(_.get(key)).getOrElse(Nil)
                     val fileName   = scanned.mediaPath.path.getFileName
                     candidates.find(_.mediaPath.path.getFileName == fileName).orElse(candidates.headOption) match {
                       case None         => (None, current)
                       case Some(chosen) =>
                         val remaining = candidates.filterNot(_ == chosen)
                         (Some(chosen), current.map(index => if (remaining.isEmpty) index - key else index.updated(key, remaining)))
                     }
                   }
                 )
    } yield claimed.flatten

  /** The known original a moved file is : it keeps its id, so its media, faces, persons, captions...
    * stay attached, and the id of the new path becomes an alias of it.
    */
  private def synchronizeRelink(
    vanished: Ref.Synchronized[Option[VanishedOriginals]],
    scanned: Original,
    originalId: OriginalId,
    previousPath: OriginalPath
  ): IO[ServiceIssue, (original: Original, moved: Boolean)] = {
    val original = scanned.copy(id = originalId)
    for {
      _ <- collections.originalAliases
             .upsert(scanned.id, _ => DaoOriginalAlias(aliasId = scanned.id, originalId = originalId))
             .mapError(err => ServiceDatabaseIssue(s"Couldn't record original alias : $err"))
             .when(scanned.id != originalId)
      _ <- originalUpsert(original)
      _ <- vanishedForget(vanished, originalId)
      _ <- synchronizeStatusUpdate(s => s.copy(movedCount = s.movedCount + 1))
      _ <- ZIO.logInfo("Original moved") @@ LogContext.original(original) @@ LogContext.kv("previousPath" -> previousPath.path.toString)
    } yield (original = original, moved = true)
  }

  /** Which known original a scanned file is - its id comes from its path :
    *   - the original with that id, at that path : the same file as before
    *   - the original with that id, elsewhere and gone from there : moved back where it was first found
    *   - the original that id is an alias of, at that path : a moved file already relinked
    *   - an original of the same store whose file is gone, with the same content : a moved file
    *   - otherwise a new original.
    * None when that id is an original found elsewhere which is still there : reported, left alone.
    */
  private def synchronizeOriginal(vanished: Ref.Synchronized[Option[VanishedOriginals]], stores: Chunk[Store])(
    scanned: Original
  ): IO[ServiceIssue, Option[(original: Original, moved: Boolean)]] = {
    val aliasTarget: IO[ServiceIssue, Option[Original]] =
      collections.originalAliases
        .fetch(scanned.id)
        .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch original alias : $err"))
        .flatMap(ZIO.foreach(_)(alias => originalGet(alias.originalId)))
        .map(_.flatten.filter(_.mediaPath == scanned.mediaPath))

    // A known file read again keeps its record, but its shooting date as read now (e.g. sub-seconds read since)
    def refreshed(known: Original): IO[ServiceIssue, Option[(original: Original, moved: Boolean)]] = {
      val original = scanned.copy(id = known.id)
      originalUpsert(known.copy(cameraShootDateTime = scanned.cameraShootDateTime))
        .when(known.cameraShootDateTime != scanned.cameraShootDateTime)
        .as(Some((original = original, moved = false)))
    }

    val logic = originalGet(scanned.id).flatMap {
      case Some(known) if known.mediaPath == scanned.mediaPath => refreshed(known)
      case Some(known)                                         =>
        originalFileExists(known).flatMap {
          case false => synchronizeRelink(vanished, scanned, known.id, known.mediaPath).asSome
          case true  =>
            (ZIO.logWarning("Original id conflict") @@ LogContext.kv("knownPath" -> known.mediaPath.path.toString)) *>
              synchronizeProblem(s"Already known as ${known.mediaPath.path} which is still there", Some(originalAbsolutePath(scanned).toString)).as(None)
        }
      case None                                                =>
        aliasTarget.flatMap {
          case Some(target) => refreshed(target)
          case None         =>
            vanishedClaim(vanished, stores, scanned).flatMap {
              case Some(found) => synchronizeRelink(vanished, scanned, found.originalId, found.mediaPath).asSome
              case None        => originalUpsert(scanned).as(Some((original = scanned, moved = false)))
            }
        }
    }
    logic @@ LogContext.original(scanned)
  }

  private def getBagForAttachment(attachment: BagAttachment): IO[ServiceIssue, Option[Bag]] = {
    // TODO first basic and naive implementation - not good for complexity
    collections.bags
      .collect(valueFilter = daoFilter => daoFilter.attachment.storeId == attachment.store.id && daoFilter.attachment.bagMediaDirectory == attachment.bagMediaDirectory)
      .mapBoth(err => ServiceDatabaseIssue(s"Couldn't collect bags : $err"), _.headOption)
      .flatMap(mayBeDaoBag => ZIO.foreach(mayBeDaoBag)(daoBag2Bag))
  }

  private def createDefaultBag(original: Original, attachment: BagAttachment): IO[ServiceIssue, Bag] = {
    for {
      autoKeywords <- keywordSentenceToKeywords(attachment.store.id, attachment.bagMediaDirectory.toString)
      bagId        <- Random.nextUUID.map(BagId.apply)
      bag           = Bag(
                        id = bagId,
                        attachment = attachment,
                        name = BagName(attachment.bagMediaDirectory.toString),
                        description = None,
                        location = original.location,
                        timestamp = original.cameraShootDateTime,
                        originalId = Some(original.id),
                        publishedOn = None,
                        keywords = autoKeywords
                      )
      _            <- collections.bags
                        .upsert(bagId, _ => bag.into[DaoBag].transform)
                        .mapError(err => ServiceDatabaseIssue(s"Couldn't create bag : $err"))
    } yield bag
  }

  private def synchronizeState(original: Original): IO[ServiceIssue, (original: Original, state: State)] = {
    val relatedBagAttachment = MediaBuilder.buildBagAttachment(original)
    val logic                = for {
      mayBeBag     <- ZIO.foreach(relatedBagAttachment)(getBagForAttachment).map(_.flatten)
      currentState <- stateGet(original.id)
      now          <- Clock.currentDateTime
      relativePath  = original.mediaPath.path
      absolutePath  = original.store.baseDirectory.path.resolve(relativePath)
      updatedState  = currentState
                        .map(state =>
                          state.copy(
                            originalLastChecked = LastChecked(now),
                            originalHash = state.originalHash.orElse(
                              HashOperations
                                .fileDigest(absolutePath)
                                .toOption
                                .map(OriginalHash.apply)
                            )
                          )
                        )
                        .getOrElse(
                          State(
                            originalId = original.id,
                            originalHash = HashOperations.fileDigest(absolutePath).toOption.map(OriginalHash.apply),
                            originalAddedOn = AddedOn(now),
                            originalLastChecked = LastChecked(now),
                            mediaLastSynchronized = None
                          )
                        )
      state        <- stateUpsert(original.id, updatedState)
    } yield (original, state)
    logic @@ LogContext.original(original)
  }

  private def synchronizeMedia(moved: Boolean)(input: (original: Original, state: State)): IO[ServiceIssue, (media: Media, state: State)] = {
    val relatedBagAttachment = MediaBuilder.buildBagAttachment(input.original)
    val logic                = for {
      mayBeBag          <- ZIO
                             .foreach(relatedBagAttachment)(attachment =>
                               getBagForAttachment(attachment)
                                 .someOrElseZIO(createDefaultBag(input.original, attachment))
                             )
      currentMediaTuple <- mediaGet(input.state.originalId) // already existing media is the source of truth !
                             .someOrElseZIO {
                               val daoMedia = DaoMedia(
                                 originalId = input.original.id,
                                 bagId = mayBeBag.map(_.id),
                                 description = None,
                                 starred = Starred(false),
                                 keywords = Set.empty,
                                 orientation = None,
                                 shootDateTime = None,
                                 userDefinedLocation = None,
                                 deductedLocation = None,
                                 userDefinedPlace = None,
                                 deductedPlace = None,
                                 timestamp = Media.computeTimestamp(None, mayBeBag, input.original),
                                 location = input.original.location.transformInto[Option[DaoLocation]]
                               )
                               collections.medias
                                 .upsert(input.original.id, _ => daoMedia)
                                 .zipLeft(assignNextPosition(input.original.id))
                                 .flatMap(daoMedia => daoMedia2Media(daoMedia).map(media => (storedMediaAccessKey(daoMedia), media)))
                                 .mapError(err => ServiceDatabaseIssue(s"Couldn't create media : $err"))
                             }
      placed            <- if (moved) synchronizeMovedMedia(currentMediaTuple.media, input.original, mayBeBag) else ZIO.succeed(currentMediaTuple.media)
      media             <- synchronizeMediaTimestamp(placed)
    } yield (media, input.state)
    logic @@ LogContext.original(input.original)
  }

  /** A media stored with another timestamp than its own (its shooting date read again with its sub-seconds, a
    * file name order not yet applied, a bag date changed...) is written again with it, so the timeline index
    * follows. The search engine gets it again only when the date moved by a second or more.
    */
  private def synchronizeMediaTimestamp(media: Media): IO[ServiceIssue, Media] =
    collections.medias
      .fetch(media.original.id)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't fetch media : $err"))
      .flatMap {
        case Some(stored) if stored.timestamp.toInstant != media.timestamp.toInstant =>
          val storedSecond = stored.timestamp.toInstant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
          val newSecond    = media.timestamp.toInstant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
          val before       = media.copy(shootDateTime = Some(ShootDateTime(stored.timestamp))) // only to unpublish it where it was
          for {
            _ <- collections.medias
                   .update(media.original.id, current => current.copy(timestamp = media.timestamp))
                   .mapError(err => ServiceDatabaseIssue(s"Couldn't update media timestamp : $err"))
            _ <- searchRepublish(media, Some(before)).when(storedSecond != newSecond)
          } yield media
        case _                                                                        => ZIO.succeed(media)
      }

  /** A moved media keeps all its own data (description, keywords, dates, locations, faces...), but
    * goes to the bag of its new directory, and is published again to the search engine.
    */
  private def synchronizeMovedMedia(current: Media, original: Original, bag: Option[Bag]): IO[ServiceIssue, Media] = {
    val moved = current.copy(original = original, bag = bag)
    if (current.bag.map(_.id) == bag.map(_.id)) ZIO.succeed(moved)
    else
      for {
        updated <- collections.medias
                     .update(current.original.id, _ => moved.transformInto[DaoMedia](using DaoMedia.transformer))
                     .mapError(err => ServiceDatabaseIssue(s"Couldn't move media to its new bag : $err"))
                     .someOrFail(ServiceDatabaseIssue(s"Couldn't find the moved media : ${current.original.id}"))
                     .flatMap(daoMedia2Media)
        _       <- searchRepublish(updated, Some(current))
      } yield updated
  }

  /** Remote processors (served by an external AI server) get skipped for the rest of a sync run once
    * they were found unavailable that many times in a row, so a server that is down costs a few
    * timeouts instead of one per photo. The photos synchronized meanwhile stay pending analysis : the
    * next synchronization tries them again.
    */
  private val remoteStepMaxConsecutiveUnavailable = 3

  /** Runs one remote processor step for the sync, never failing it. `reachedServer` tells from the
    * step's result whether the server really answered - only that resets the unavailability count,
    * since a step with nothing to do (e.g. no face in the photo) proves nothing about the server.
    *
    * @return
    *   whether the step is done with this photo : false when its server was unavailable or skipped, to
    *   try it again later, true otherwise - a failure of the photo itself is reported, not retried.
    */
  private def synchronizeRemoteStep[A](breaker: Ref[Map[String, Int]], name: String, original: Original)(
    step: IO[ServiceIssue, A]
  )(reachedServer: A => Boolean): UIO[Boolean] =
    breaker.get.flatMap { counts =>
      if (counts.getOrElse(name, 0) >= remoteStepMaxConsecutiveUnavailable) ZIO.succeed(false)
      else
        step.foldZIO(
          {
            case err: ServiceUnavailableIssue =>
              for {
                count <- breaker.modify { current =>
                           val count = current.getOrElse(name, 0) + 1
                           (count, current.updated(name, count))
                         }
                _     <- ZIO.logWarning("Remote step unavailable") @@ LogContext.kv("step" -> name, "consecutiveUnavailable" -> count, "error" -> err.getMessage)
                _     <- ((ZIO.logError("Remote step skipped for the rest of this synchronization, its server looks down - the next synchronization tries again") @@ LogContext.kv("step" -> name)) *>
                           synchronizeStatusUpdate(s => s.copy(unavailableSteps = (s.unavailableSteps :+ name).distinct)) *>
                           synchronizeProblem(s"$name skipped for the rest of this synchronization, its server looks down : ${err.getMessage}", None))
                           .when(count == remoteStepMaxConsecutiveUnavailable)
              } yield false
            case err                          =>
              (ZIO.logWarning("Remote step failed") @@ LogContext.kv("step" -> name, "error" -> err.getMessage)) *>
                synchronizeProblem(s"$name failed : ${err.getMessage}", Some(original.mediaPath.path.toString)).as(true)
          },
          result => breaker.update(_.updated(name, 0)).when(reachedServer(result)).as(true)
        )
    }

  /** Runs one local processor step for the sync, never failing it : a photo a processor can't handle
    * must not stop the others, it is reported in the synchronization status instead.
    */
  private def synchronizeLocalStep(name: String, original: Original)(step: IO[ServiceIssue, Any]): UIO[Unit] = {
    def report(message: String) =
      (ZIO.logWarning("Processor step failed") @@ LogContext.kv("step" -> name, "error" -> message)) *>
        synchronizeProblem(s"$name failed : $message", Some(original.mediaPath.path.toString))
    step.unit
      .catchAll(err => report(err.getMessage))
      .catchAllDefect(defect => report(Option(defect.getMessage).getOrElse(defect.getClass.getSimpleName)))
  }

  /** The local processors, all a new media needs to be shown and published : no AI server involved. */
  private def synchronizeLocalProcessors(input: (media: Media, state: State)): UIO[(media: Media, state: State)] = {
    val original   = input.media.original
    val originalId = original.id
    val logic      = for {
      _ <- synchronizeLocalStep("Normalization", original)(originalNormalized(originalId)) // first, the other processors work from the normalized rendition
      _ <- synchronizeLocalStep("Miniatures", original)(originalMiniatures(originalId))
    } yield input
    logic @@ LogContext.media(input.media)
  }

  /** One AI model run over a whole chunk of medias before the next model is used, so that the AI server
    * loads each model once per chunk instead of switching models at every photo.
    *
    * @param warmUp
    *   loads the pass's model on its server before the first photo, best effort
    * @param run
    *   the pass's steps for one photo, telling whether they are done with it (see [[synchronizeRemoteStep]])
    */
  private case class SynchronizeAnalysisPass(
    name: String,
    warmUp: UIO[Any],
    run: (Ref[Map[String, Int]], Original) => UIO[Boolean]
  )

  /** In that order : the quick ones first, captions - by far the slowest - last. */
  private lazy val synchronizeAnalysisPasses: List[SynchronizeAnalysisPass] = List(
    SynchronizeAnalysisPass(
      name = "Faces",
      warmUp = processors.faces.flatMap(_.warmUp()).ignore *> processors.faceFeatures.flatMap(_.warmUp()).ignore,
      run = (breaker, original) =>
        for {
          detected <- synchronizeRemoteStep(breaker, "Faces detection", original)(originalFaces(original.id))(_.exists(_.status.successful))
          features <- synchronizeRemoteStep(breaker, "Face features", original)(originalFacesFeatures(original.id))(_.exists(_.features.nonEmpty))
        } yield detected && features
    ),
    SynchronizeAnalysisPass(
      name = "Objects",
      warmUp = processors.objects.flatMap(_.warmUp()).ignore,
      run = (breaker, original) => synchronizeRemoteStep(breaker, "Objects detection", original)(originalObjects(original.id))(_.exists(_.status.successful))
    ),
    SynchronizeAnalysisPass(
      name = "Similarity",
      warmUp = processors.mediaFeatures.flatMap(_.warmUp()).ignore,
      run = (breaker, original) => synchronizeRemoteStep(breaker, "Media features", original)(originalMediaFeatures(original.id))(_.exists(_.features.isDefined))
    ),
    SynchronizeAnalysisPass(
      name = "Captions",
      warmUp = processors.caption.flatMap(_.warmUp()).ignore,
      // no-op unless the captioner is enabled
      run = (breaker, original) => synchronizeRemoteStep(breaker, "Caption", original)(originalCaption(original.id))(_.exists(_.status.successful))
    )
  )

  /** Location induction and place resolution enrich a media from its neighbours or from its
    * coordinates : when that fails the media is still published, without the enrichment.
    */
  private def synchronizeEnrichment(name: String)(
    step: ((media: Media, state: State)) => IO[ServiceIssue, (media: Media, state: State)]
  )(input: (media: Media, state: State)): UIO[(media: Media, state: State)] =
    step(input).catchAll(err =>
      (ZIO.logWarning("Enrichment step failed") @@ LogContext.media(input.media) @@ LogContext.kv("step" -> name, "error" -> err.getMessage)) *>
        synchronizeProblem(s"$name failed : ${err.getMessage}", Some(input.media.original.mediaPath.path.toString)).as(input)
    )

  // TODO generic utility function
  def zstreamGenerator[R, E, A](first: ZIO[R, E, Option[A]])(next: A => ZIO[R, E, Option[A]]): ZStream[R, E, A] =
    ZStream.fromZIO(first).flatMap {
      case None        => ZStream.empty
      case Some(start) => ZStream.paginateZIO(start)(a => next(a).map(n => (a, n)))
    }

  private val locationInductionWindowSeconds = 3 * 3600

  /** Only media with a GPS reading are deduction sources (a user-defined location alone is not - on
    * scans, the date is often a placeholder shared by unrelated photos), but a user correction of that
    * reading (a wrong fix) is what gets propagated. Deductions are never chained.
    */
  private def sourceLocation(media: Media): Option[Location] =
    if (!media.original.hasLocation) None
    else media.userDefinedLocation.filter(_.isValid).orElse(media.original.location)

  private def inductionNeighbour(center: Media)(current: Media): Boolean = {
    val sameUser       = current.original.store.ownerId == center.original.store.ownerId
    val elapsedSeconds = Math.abs(current.timestamp.toEpochSecond - center.timestamp.toEpochSecond)
    (elapsedSeconds < locationInductionWindowSeconds) && sameUser
  }

  /** Walks the timeline index from the media, by the index's own keys : a media whose timestamp moved
    * since it was last written (a bag or date edit) is still indexed at its former one, and resuming from
    * its recomputed key would silently skip the medias in between.
    */
  private def timelineWalk(media: Media, backward: Boolean): ZStream[Any, ServiceIssue, MediaTuple] =
    ZStream
      .unfoldZIO(buildMediaAccessKey(media).toNative) { key =>
        (if (backward) collections.originalIdByTimestamp.previous(key) else collections.originalIdByTimestamp.next(key))
          .mapError(err => ServiceDatabaseIssue(s"Couldn't walk the timeline index: $err"))
          .flatMap(ZIO.foreach(_)((indexKey, originalId) => mediaGet(originalId).map(found => (found, indexKey))))
      }
      .collectSome

  private def previousMedias(media: Media): ZStream[Any, ServiceIssue, MediaTuple] = timelineWalk(media, backward = true)

  private def nextMedias(media: Media): ZStream[Any, ServiceIssue, MediaTuple] = timelineWalk(media, backward = false)

  private type InductionSource = (media: Media, location: Location)

  /** Given the closest sources before and after the media (each within the induction window) */
  private def inductionFrom(media: Media, firstPrev: Option[InductionSource], firstNext: Option[InductionSource]): Option[Location] = {
    val validDistance             = firstPrev
      .flatMap(fp => firstNext.map(fn => fp.location.distanceTo(fn.location)))
      .exists(_ < 750) // meters // TODO add config parameter
    val inductedLocationInMiddle  = if (validDistance) firstPrev.map(_.location) else None
    val inductedLocationFirstShot =
      if (
        firstPrev.isEmpty
        && firstNext.exists(fn => fn.media.timestamp.toEpochSecond - media.timestamp.toEpochSecond < 30 * 60) // 30 minutes // TODO add config parameter
      )
        firstNext.map(_.location)
      else None
    inductedLocationFirstShot.orElse(inductedLocationInMiddle)
  }

  // TODO of course too slow (but simpler than keeping a buffer window : for all 114795 photos, 17m30s with induction 10m41s without )
  private def induceLocation(media: Media): IO[ServiceIssue, Option[Location]] = {
    if (media.original.hasLocation) ZIO.none
    else {
      def firstLocated(neighbours: ZStream[Any, ServiceIssue, MediaTuple]) =
        neighbours
          .map(_.media)
          .takeWhile(inductionNeighbour(media))
          .map(neighbour => sourceLocation(neighbour).map(location => (media = neighbour, location = location)))
          .collectSome
          .runHead

      for {
        firstPrev <- firstLocated(previousMedias(media))
        firstNext <- firstLocated(nextMedias(media))
      } yield inductionFrom(media, firstPrev, firstNext)
    }
  }

  /** `induceLocation` for the media at `index` of a timeline-ordered window covering its whole induction
    * window - no database access.
    */
  private def induceLocationIn(window: IndexedSeq[Media], index: Int): Option[Location] = {
    val media = window(index)
    if (media.original.hasLocation) None
    else {
      def firstLocated(indexes: Range): Option[InductionSource] =
        indexes.iterator
          .map(window)
          .takeWhile(inductionNeighbour(media))
          .flatMap(neighbour => sourceLocation(neighbour).map(location => (media = neighbour, location = location)))
          .nextOption()
      inductionFrom(media, firstLocated(index - 1 to 0 by -1), firstLocated(index + 1 until window.size))
    }
  }

  // may need several executions to fully be able to induce locations
  private def locationInduction(input: (media: Media, state: State)): IO[ServiceIssue, (media: Media, state: State)] = {
    if (input.media.original.hasLocation || input.media.deductedLocation.exists(_.isValid)) ZIO.succeed(input)
    else
      for {
        inductedLocation <- induceLocation(input.media)
        updatedMedia      = input.media.copy(deductedLocation = inductedLocation)
        // also clears a legacy (0, 0) deduction when nothing better can be induced
        _                <- mediaUpdate(input.media.original.id, updatedMedia).when(inductedLocation != input.media.deductedLocation)
      } yield (updatedMedia, input.state)
  }

  override def locationInduce(originalId: OriginalId): IO[ServiceIssue, Option[Location]] =
    mediaGet(originalId)
      .someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      .flatMap(tuple => induceLocation(tuple.media))

  /** Stores the given deduction, and re-resolves the deducted place when the effective location moved
    * (or always with `forcePlace`, for a media whose own location was just changed). Goes through the
    * key-based `mediaUpdate` so the search document follows.
    */
  private def storeDeductions(tuple: MediaTuple, inductedLocation: Option[Location], forcePlace: Boolean): IO[ServiceIssue, Boolean] = {
    val media        = tuple.media
    val withLocation = media.copy(deductedLocation = inductedLocation)
    val resolvePlace = media.userDefinedPlace.isEmpty && (forcePlace || withLocation.location != media.location)
    val logic        = for {
      deductedPlace <- if (!resolvePlace) ZIO.succeed(media.deductedPlace)
                       else
                         ZIO
                           .foreach(withLocation.location)(loc =>
                             processors.geoPlace
                               .flatMap(_.resolve(loc.latitude.doubleValue, loc.longitude.doubleValue))
                               .mapError(err => ServiceInternalIssue(s"Unable to reverse-geocode : $err"))
                           )
                           .map(_.flatten)
      updatedMedia   = withLocation.copy(deductedPlace = deductedPlace)
      changed        = updatedMedia != media
      _             <- mediaUpdate(tuple.key, updatedMedia).when(changed)
    } yield changed
    logic.uninterruptible
  }

  override def locationInductionRefresh(originalId: OriginalId): IO[ServiceIssue, Boolean] =
    for {
      tuple   <- mediaGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      induced <- induceLocation(tuple.media)
      changed <- storeDeductions(tuple, induced, forcePlace = false)
    } yield changed

  /** The center and every media whose induction window overlaps its own, in timeline order - loaded
    * once, so that a whole run of photos without GPS is induced without walking the timeline again for
    * each of them.
    */
  private def inductionWindow(center: MediaTuple): IO[ServiceIssue, (window: Chunk[MediaTuple], centerIndex: Int)] = {
    def around(neighbours: ZStream[Any, ServiceIssue, MediaTuple]) =
      neighbours
        .takeWhile(tuple => Math.abs(tuple.media.timestamp.toEpochSecond - center.media.timestamp.toEpochSecond) < 2 * locationInductionWindowSeconds)
        .runCollect
    for {
      before <- around(previousMedias(center.media))
      after  <- around(nextMedias(center.media))
    } yield (window = (before.reverse :+ center) ++ after, centerIndex = before.size)
  }

  /** A source's location is only ever used by the medias without GPS lying between it and the next
    * source, on each side, within the induction window - with the location induced for them now. None
    * for a media which is not a source.
    */
  private def inductionDependents(center: MediaTuple): IO[ServiceIssue, Chunk[(media: MediaTuple, induced: Option[Location])]] =
    if (!center.media.original.hasLocation) ZIO.succeed(Chunk.empty)
    else
      inductionWindow(center).map { (window, centerIndex) =>
        val medias = window.map(_.media)
        def segment(indexes: Range) =
          indexes.takeWhile(i => inductionNeighbour(center.media)(medias(i)) && !medias(i).original.hasLocation)
        val dependents = segment(centerIndex - 1 to 0 by -1).reverse ++ segment(centerIndex + 1 until medias.size)
        Chunk.from(dependents).map(i => (media = window(i), induced = induceLocationIn(medias, i)))
      }

  override def locationInductionAround(originalId: OriginalId): IO[ServiceIssue, Chunk[(media: MediaTuple, induced: Option[Location])]] =
    mediaGet(originalId)
      .someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      .flatMap(inductionDependents)

  override def locationInductionRefreshAround(originalId: OriginalId): IO[ServiceIssue, Int] =
    for {
      center     <- mediaGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      dependents <- inductionDependents(center)
      changed    <- storeDeductions(center, center.media.deductedLocation, forcePlace = true) // only its place follows its own correction
      refreshed  <- ZIO.foreach(dependents)(dependent => storeDeductions(dependent.media, dependent.induced, forcePlace = false))
    } yield (changed +: refreshed).count(identity)

  /** Fills `deductedPlace` from the media's effective location (offline reverse-geocoding), once,
    * right after `locationInduction` so an induced location is taken into account. Never overwrites
    * a user-defined or already-deducted place; a resolver that loaded nothing simply yields no
    * place.
    */
  private def placeResolution(input: (media: Media, state: State)): IO[ServiceIssue, (media: Media, state: State)] = {
    if (input.media.userDefinedPlace.isDefined || input.media.deductedPlace.isDefined) ZIO.succeed(input)
    else
      input.media.location match {
        case None      => ZIO.succeed(input)
        case Some(loc) =>
          for {
            resolved    <- processors.geoPlace
                             .flatMap(_.resolve(loc.latitude.doubleValue, loc.longitude.doubleValue))
                             .mapError(err => ServiceInternalIssue(s"Unable to reverse-geocode : $err"))
            updatedMedia = input.media.copy(deductedPlace = resolved)
            _           <- mediaUpdate(input.media.original.id, updatedMedia).when(resolved.isDefined)
          } yield (updatedMedia, input.state)
      }
  }

  /** Best-effort: re-publish one media's `SaoMedia` document after a mutation (metadata edit,
    * face identification, ...), so search results reflect the change without a full reindex.
    *
    * No-op when search is disabled (`SearchService` swallows it). A shoot-date edit changes
    * `media.timestamp`, hence the monthly index the doc belongs to, so the now-orphaned copy in
    * `previous`'s index is deleted first. Never fails the caller: LMDB is the source of truth and
    * a search-engine hiccup must not roll back or block the write - it is logged and swallowed.
    */
  private def searchRepublish(current: Media, previous: Option[Media]): UIO[Unit] = {
    val logic =
      for {
        _        <- ZIO.foreachDiscard(previous.filter(_.timestamp != current.timestamp))(old => search.unpublish(old))
        mayState <- stateGet(current.original.id)
        _        <- ZIO.foreachDiscard(mayState)(state => buildMediaBag(current, state).flatMap(bag => search.publish(Chunk.single(bag))))
      } yield ()
    logic.catchAll(err => ZIO.logWarning("Search re-publish failed") @@ LogContext.media(current) @@ LogContext.kv("error" -> err))
  }

  // Pure reads of stored processor results : unlike `originalXxx`, never compute a missing one.
  private def storedProcessed[D, A](collection: String, fetch: IO[Any, Option[D]])(convert: D => IO[ServiceIssue, A]): IO[ServiceIssue, Option[A]] =
    fetch
      .mapError(err => ServiceDatabaseIssue(s"Unable to fetch $collection from database: $err"))
      .flatMap(mayBeFound => ZIO.foreach(mayBeFound)(convert))

  /** Assembles the search-engine payload for one media by joining in every processor result the
    * `SaoMedia` document needs.
    *
    * Only reads what is stored : a processor that failed during the sync (it is logged and ignored
    * there) must not be retried here, where a second failure would abort the whole publish batch -
    * the media is published without that result instead.
    */
  private def buildMediaBag(media: Media, state: State): IO[ServiceIssue, MediaBag] = {
    val originalId = media.original.id
    for {
      classifications <- storedProcessed("classifications", collections.classifications.fetch(originalId))(daoClassificationsToClassifications)
      objects         <- storedProcessed("objects", collections.objects.fetch(originalId))(daoDetectedObjectsToDetectedObjects)
      miniatures      <- storedProcessed("miniatures", collections.miniatures.fetch(originalId))(daoMiniaturesToMiniatures)
      faces           <- storedProcessed("faces", collections.originalFaces.fetch(originalId))(daoFacesToFaces)
      normalized      <- storedProcessed("normalized", collections.normalized.fetch(originalId))(daoNormalizedToNormalized)
      autoDescription <- mediaCaptionGet(originalId) // pure read: never triggers a (slow) model call here
      personIds        = faces.toList.flatMap(_.faces).flatMap(_.identifiedPersonId).distinct
      persons         <- ZIO.foreach(personIds)(personGet).map(_.flatten)
    } yield MediaBag(
      media = media,
      state = state,
      processedClassifications = classifications,
      processedObjects = objects,
      processedFaces = faces,
      processedMiniatures = miniatures,
      processedNormalized = normalized,
      autoDescription = autoDescription,
      persons = persons
    )
  }

  /** Publishes the medias to the search engine, then marks them synchronized, their AI analysis still
    * pending or not.
    */
  private def synchronizeSearchEngine(inputs: Chunk[(media: Media, state: State)], analysisPending: OriginalId => Boolean): IO[ServiceIssue, Chunk[MediaBag]] = {
    val logic = for {
      now       <- Clock.currentDateTime.map(LastSynchronized.apply)
      bag       <- ZIO.foreach(inputs)(input => buildMediaBag(input.media, input.state))
      published <- search
                     .publish(bag)
                     .mapError(err => ServiceInternalIssue(s"Unable to publish media to search engine : $err"))
      _         <- ZIO.foreach(inputs)(input =>
                     stateUpsert(
                       input.media.original.id,
                       input.state.copy(mediaLastSynchronized = Some(now), mediaAnalysisPending = analysisPending(input.media.original.id))
                     )
                   )
    } yield bag // TODO no transaction take care
    logic
  }

  override def searchPublish(originalId: OriginalId): IO[ServiceIssue, Unit] = {
    for {
      tuple <- mediaGet(originalId).someOrFail(ServiceDatabaseIssue(s"Couldn't find media : $originalId"))
      state <- stateGet(originalId).someOrFail(ServiceDatabaseIssue(s"No state for original : $originalId"))
      bag   <- buildMediaBag(tuple.media, state)
      _     <- search
                 .publish(Chunk.single(bag))
                 .mapError(err => ServiceInternalIssue(s"Unable to publish media to search engine : $err"))
    } yield ()
  }

  override def searchReindexAll(): IO[ServiceIssue, Long] = {
    val batchSize = 50
    val publishAll =
      mediaList()
        .mapZIO(tuple =>
          stateGet(tuple.media.original.id)
            .someOrFail(ServiceDatabaseIssue(s"No state for original : ${tuple.media.original.id}"))
            .flatMap(state => buildMediaBag(tuple.media, state))
        )
        .grouped(batchSize)
        .mapZIO(bags => search.publish(bags).as(bags.size.toLong))
        .runSum
    (search.clear() *> publishAll)
      .mapError(err => ServiceInternalIssue(s"Search reindex failed : $err"))
  }

  // -------------------------------------------------------------------------------------------------------------------
  // Synchronization runs : at most one at a time, in a daemon fiber, followed through `synchronizeStatusRef`.

  /** How many completed medias the remaining time estimation looks back at. */
  private val synchronizeEtaWindow = 100

  /** Medias are published to the search engine (and marked synchronized) by groups of that size. */
  private val synchronizePublishGroupSize = 50

  private def synchronizeStatusUpdate(f: SynchronizeStatus => SynchronizeStatus): UIO[Unit] =
    Clock.currentDateTime.flatMap(now => synchronizeStatusRef.update(status => f(status).copy(lastUpdated = Some(now))))

  private def synchronizeProblem(message: String, path: Option[String]): UIO[Unit] =
    Clock.currentDateTime.flatMap(now =>
      synchronizeStatusRef.update(status =>
        status.copy(
          lastUpdated = Some(now),
          problemCount = status.problemCount + 1,
          problems = (SynchronizeProblem(now, message, path) :: status.problems).take(SynchronizeStatus.maxProblems)
        )
      )
    )

  private def describeIssue(issue: Throwable): String =
    (Option(issue.getMessage).toList ++ Option(issue.getCause).flatMap(cause => Option(cause.getMessage)).toList).distinct match {
      case Nil      => issue.getClass.getSimpleName
      case messages => messages.mkString(" : ")
    }

  private def storeLabel(store: Store): String = store.name.map(_.text).getOrElse(store.baseDirectory.path.toString)

  /** Every file found in the stores gets its original, state and media records, then the ones never
    * synchronized are returned for the processing phase. A store that can't be walked (missing
    * directory, unreadable sub-directory...) is reported and skipped, the others are still scanned.
    */
  private def synchronizeScan(stores: Chunk[Store], searchConfig: FileSystemSearchCoreConfig, searchFilter: SearchFilter, stop: Promise[Nothing, Unit]): IO[ServiceIssue, Chunk[OriginalId]] = {
    def storeOriginals(store: Store, index: Int): ZStream[Any, Nothing, Either[OriginalIssue, Original]] = {
      val label = storeLabel(store)
      ZStream.fromZIO(synchronizeStatusUpdate(_.copy(storeIndex = index + 1, currentStore = Some(label)))).drain ++
        ZStream
          .acquireReleaseWith(ZIO.attemptBlocking(FileSystemSearch.originalsStreamFromSearchRoot(store, searchConfig, Some(searchFilter))).absolve)(javaStream =>
            ZIO.succeed(javaStream.close())
          )
          .flatMap(javaStream => ZStream.fromJavaStream(javaStream))
          .catchAll(err =>
            ZStream.fromZIO(
              (ZIO.logError("Store scan failed") @@ LogContext.kv("store" -> label, "error" -> describeIssue(err))) *>
                synchronizeProblem(s"Store $label not fully scanned : ${describeIssue(err)}", Some(store.baseDirectory.path.toString))
            ).drain
          )
    }

    def scanned(vanished: Ref.Synchronized[Option[VanishedOriginals]])(found: Either[OriginalIssue, Original]): IO[ServiceIssue, Option[OriginalId]] = found match {
      case Left(issue)     =>
        (ZIO.logWarning("Unreadable file") @@ LogContext.kv("path" -> issue.path, "error" -> describeIssue(issue))) *>
          synchronizeStatusUpdate(s => s.copy(checkedCount = s.checkedCount + 1, unreadableCount = s.unreadableCount + 1)) *>
          synchronizeProblem(s"Unreadable file : ${describeIssue(issue)}", Some(issue.path.toString)).as(None)
      case Right(scannedOriginal) =>
        for {
          _        <- synchronizeStatusUpdate(s => s.copy(checkedCount = s.checkedCount + 1))
          resolved <- ZIO.blocking(synchronizeOriginal(vanished, stores)(scannedOriginal))
          inputs   <- ZIO.foreach(resolved)(found => ZIO.blocking(synchronizeState(found.original).flatMap(synchronizeMedia(found.moved))))
          toProcess = inputs.filter(_.state.mediaLastSynchronized.isEmpty).map(_.media.original.id)
          _        <- synchronizeStatusUpdate(s => s.copy(toProcessCount = s.toProcessCount + 1)).when(toProcess.isDefined)
        } yield toProcess
    }

    Ref.Synchronized.make(Option.empty[VanishedOriginals]).flatMap(vanished =>
      ZStream
        .fromIterable(stores.zipWithIndex)
        .flatMap(storeOriginals)
        .rechunk(1) // so a stop request is seen between two files
        .haltWhen(stop)
        .mapZIO(scanned(vanished))
        .collectSome
        .runCollect
    )
  }

  private def synchronizeLoad(originalId: OriginalId): IO[ServiceIssue, Option[(media: Media, state: State)]] =
    for {
      mayBeTuple <- mediaGet(originalId)
      mayBeState <- stateGet(originalId)
    } yield mayBeTuple.zip(mayBeState).map((tuple, state) => (media = tuple.media, state = state))

  private def synchronizeCurrentMedia(media: Media): UIO[Unit] =
    synchronizeStatusUpdate(_.copy(currentMedia = Some(SynchronizeCurrentMedia(buildMediaAccessKey(media), media.original.mediaPath.path.toString))))

  /** Makes the medias found never synchronized available quickly : the local processors only
    * (normalization, miniatures, location and place deduction), then publication to the search engine
    * by groups, which marks them synchronized with their AI analysis pending. A stop request lets the
    * media in progress finish and the group being built get published, a later run takes care of the
    * others.
    */
  private def synchronizeProcess(toProcess: Chunk[OriginalId], stop: Promise[Nothing, Unit]): IO[ServiceIssue, Unit] = {
    def processed(input: (media: Media, state: State)): UIO[Unit] =
      for {
        nowMillis <- Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
        _         <- synchronizeCompletionsRef.update(completions => (completions :+ nowMillis).takeRight(synchronizeEtaWindow + 1))
        _         <- synchronizeStatusUpdate(s => s.copy(processedCount = s.processedCount + 1))
      } yield ()

    for {
      now       <- Clock.currentDateTime
      nowMillis <- Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
      _         <- synchronizeCompletionsRef.set(Chunk.single(nowMillis))
      _         <- synchronizeStatusUpdate(_.copy(phase = SynchronizePhase.Processing, processingStartedAt = Some(now), currentStore = None))
      _         <- ZStream
                     .fromChunk(toProcess)
                     .rechunk(1)
                     .haltWhen(stop)
                     .mapZIO(originalId => ZIO.blocking(synchronizeLoad(originalId)))
                     .collectSome
                     .tap(input => (ZIO.logInfo("Synchronizing media") @@ LogContext.media(input.media)) *> synchronizeCurrentMedia(input.media))
                     .mapZIO(input =>
                       ZIO.blocking(
                         synchronizeLocalProcessors(input)
                           .flatMap(synchronizeEnrichment("Location induction")(locationInduction))
                           .flatMap(synchronizeEnrichment("Place resolution")(placeResolution))
                           .tap(processed)
                           .uninterruptible
                       )
                     )
                     .grouped(synchronizePublishGroupSize)
                     .mapZIO(group =>
                       ZIO.blocking(synchronizeSearchEngine(group, _ => true).uninterruptible) *>
                         synchronizeStatusUpdate(s => s.copy(indexedCount = s.indexedCount + group.size))
                     )
                     .runDrain
    } yield ()
  }

  /** The AI analysis goes through the medias pending by chunks of that size : each AI model runs over a
    * whole chunk before the next one, so it is loaded once per chunk, and the results of a chunk are
    * published to the search engine as soon as it is done.
    */
  private val synchronizeAnalysisChunkSize = 200

  /** The medias published with their AI analysis still to do, by this run or by an earlier one that was
    * stopped or found an AI server down.
    */
  private def synchronizeAnalysisPending: IO[ServiceIssue, Chunk[OriginalId]] =
    collections.states
      .stream()
      .filter(_.mediaAnalysisPending)
      .map(_.originalId)
      .runCollect
      .mapError(err => ServiceDatabaseIssue(s"Couldn't collect the states pending analysis : $err"))

  /** Runs every analysis pass over the chunk, one model after the other, then publishes the chunk again
    * to the search engine. The medias some step couldn't be done for (stop requested, AI server down)
    * stay pending, for the next synchronization.
    */
  private def synchronizeAnalyseChunk(chunk: Chunk[OriginalId], breaker: Ref[Map[String, Int]], stop: Promise[Nothing, Unit]): IO[ServiceIssue, Unit] = {
    val passes = synchronizeAnalysisPasses

    def runPass(inputs: Chunk[(media: Media, state: State)], done: Ref[Map[OriginalId, Int]])(pass: SynchronizeAnalysisPass, index: Int): UIO[Unit] =
      for {
        _ <- synchronizeStatusUpdate(_.copy(analysisStep = Some(SynchronizeAnalysisStep(pass.name, index + 1, passes.size, 0, inputs.size))))
        _ <- (ZIO.logInfo("Analysis pass") @@ LogContext.kv("pass" -> pass.name, "medias" -> inputs.size)) *> pass.warmUp
        _ <- ZStream
               .fromChunk(inputs)
               .rechunk(1)
               .haltWhen(stop)
               .mapZIO(input =>
                 synchronizeCurrentMedia(input.media) *>
                   ZIO.blocking(pass.run(breaker, input.media.original) @@ LogContext.media(input.media)).uninterruptible.flatMap { completed =>
                     done.update(counts => counts.updated(input.media.original.id, counts.getOrElse(input.media.original.id, 0) + 1)).when(completed) *>
                       synchronizeStatusUpdate(s => s.copy(analysisStep = s.analysisStep.map(step => step.copy(processedCount = step.processedCount + 1))))
                   }
               )
               .runDrain
      } yield ()

    for {
      inputs    <- ZIO.blocking(ZIO.foreach(chunk)(synchronizeLoad)).map(_.flatten)
      done      <- Ref.make(Map.empty[OriginalId, Int]) // passes done, by media
      _         <- ZIO.foreachDiscard(passes.zipWithIndex)((pass, index) => runPass(inputs, done)(pass, index).unlessZIO(stop.isDone))
      counts    <- done.get
      completed  = (originalId: OriginalId) => counts.getOrElse(originalId, 0) == passes.size
      refreshed <- ZIO.blocking(ZIO.foreach(inputs)(input => synchronizeLoad(input.media.original.id))).map(_.flatten) // edited meanwhile, perhaps
      _         <- ZIO.blocking(synchronizeSearchEngine(refreshed, originalId => !completed(originalId)).uninterruptible)
      analysed   = refreshed.count(input => completed(input.media.original.id))
      nowMillis <- Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
      _         <- synchronizeCompletionsRef.update(completions => completions.take(1) :+ nowMillis)
      _         <- synchronizeStatusUpdate(s =>
                     s.copy(
                       analysedCount = s.analysedCount + analysed,
                       analysisDeferredCount = s.analysisDeferredCount + (chunk.size - analysed)
                     )
                   )
    } yield ()
  }

  /** Runs the AI models on every media pending analysis, the ones just published and the ones left
    * pending by earlier runs. The medias are already searchable : their analysis only adds faces,
    * objects, visual similarity and captions to them.
    */
  private def synchronizeAnalyse(stop: Promise[Nothing, Unit]): IO[ServiceIssue, Unit] =
    for {
      pending   <- ZIO.blocking(synchronizeAnalysisPending)
      _         <- ZIO.logInfo("Synchronization analysis") @@ LogContext.kv("toAnalyse" -> pending.size)
      breaker   <- Ref.make(Map.empty[String, Int]) // per run : a new sync tries the remote servers again
      now       <- Clock.currentDateTime
      nowMillis <- Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
      _         <- synchronizeCompletionsRef.set(Chunk.single(nowMillis))
      _         <- synchronizeStatusUpdate(
                     _.copy(phase = SynchronizePhase.Analysing, analysisStartedAt = Some(now), toAnalyseCount = pending.size, currentStore = None, currentMedia = None)
                   )
      _         <- ZIO.foreachDiscard(pending.grouped(synchronizeAnalysisChunkSize).toList)(chunk => synchronizeAnalyseChunk(chunk, breaker, stop).unlessZIO(stop.isDone))
      _         <- synchronizeStatusUpdate(_.copy(analysisStep = None, currentMedia = None))
    } yield ()

  private def synchronizeRun(addedThoseLastDays: Option[Int], stop: Promise[Nothing, Unit]): IO[ServiceIssue, Unit] = {
    val searchFilter = new SearchFilter {
      private val since                                                  = OffsetDateTime.now().minusDays(addedThoseLastDays.getOrElse(0).toLong)
      override def fileLastModifiedCriteria: FileLastModified => Boolean = fileLastModified => addedThoseLastDays.isEmpty || fileLastModified.offsetDateTime.isAfter(since)
    }
    for {
      _             <- ZIO.logInfo("Synchronization started") @@ LogContext.kv("addedThoseLastDays" -> addedThoseLastDays.getOrElse("all"))
      stores        <- storeList().runCollect
      serviceConfig <- ServiceConfig.config.mapError(err => ServiceInternalIssue(s"Unable to retrieve service configuration : $err"))
      _             <- synchronizeStatusUpdate(_.copy(storeCount = stores.size))
      toProcess     <- synchronizeScan(stores, serviceConfig.fileSystemSearch.toCoreConfig, searchFilter, stop)
      _             <- ZIO.logInfo("Synchronization scan done") @@ LogContext.kv("toProcess" -> toProcess.size)
      _             <- synchronizeProcess(toProcess, stop).unlessZIO(stop.isDone)
      _             <- synchronizeAnalyse(stop).unlessZIO(stop.isDone)
    } yield ()
  }

  private def synchronizeFinished(exit: Exit[ServiceIssue, Unit], stop: Promise[Nothing, Unit]): UIO[Unit] =
    for {
      now     <- Clock.currentDateTime
      stopped <- stop.isDone
      failure  = exit.causeOption.filterNot(_.isInterruptedOnly).map(cause => describeIssue(cause.squash))
      outcome  = if (failure.isDefined) SynchronizeOutcome.Failed else if (stopped || exit.isInterrupted) SynchronizeOutcome.Stopped else SynchronizeOutcome.Completed
      status  <- synchronizeStatusRef.get
      run      = SynchronizeRun(
                   addedThoseLastDays = status.addedThoseLastDays,
                   startedAt = status.startedAt.getOrElse(now),
                   finishedAt = now,
                   outcome = outcome,
                   checkedCount = status.checkedCount,
                   movedCount = status.movedCount,
                   toProcessCount = status.toProcessCount,
                   processedCount = status.processedCount,
                   toAnalyseCount = status.toAnalyseCount,
                   analysedCount = status.analysedCount,
                   analysisDeferredCount = status.analysisDeferredCount,
                   problemCount = status.problemCount,
                   failure = failure
                 )
      _       <- synchronizeStatusUpdate(
                   _.copy(running = false, phase = SynchronizePhase.Idle, currentStore = None, currentMedia = None, analysisStep = None, lastRun = Some(run))
                 )
      _       <- failure match {
                   case Some(message) => ZIO.logError("Synchronization failed") @@ LogContext.kv("error" -> message)
                   case None          => ZIO.logInfo("Synchronization finished") @@ LogContext.kv("outcome" -> outcome, "processed" -> status.processedCount)
                 }
    } yield ()

  override def synchronizeStart(addedThoseLastDays: Option[Int]): IO[ServiceIssue, Unit] =
    synchronizeRunRef.updateZIO {
      case running @ Some(_) => ZIO.succeed(running) // already running
      case None              =>
        for {
          now   <- Clock.currentDateTime
          stop  <- Promise.make[Nothing, Unit]
          _     <- synchronizeCompletionsRef.set(Chunk.empty)
          _     <- synchronizeStatusRef.update(previous =>
                     SynchronizeStatus.empty.copy(
                       running = true,
                       phase = SynchronizePhase.Scanning,
                       addedThoseLastDays = addedThoseLastDays,
                       startedAt = Some(now),
                       lastUpdated = Some(now),
                       lastRun = previous.lastRun
                     )
                   )
          fiber <- synchronizeRun(addedThoseLastDays, stop)
                     .onExit(exit => synchronizeFinished(exit, stop) *> synchronizeRunRef.set(None))
                     .ignore
                     .forkDaemon
        } yield Some(SynchronizeRunHandle(fiber, stop))
    }

  override def synchronizeWait(): IO[ServiceIssue, Unit] =
    synchronizeRunRef.get.flatMap(ZIO.foreachDiscard(_)(_.fiber.join))

  override def synchronizeStop(): IO[ServiceIssue, Unit] =
    synchronizeRunRef.get.flatMap(
      ZIO.foreachDiscard(_)(handle =>
        (ZIO.logInfo("Synchronization stop requested") *>
          synchronizeStatusUpdate(s => if (s.running) s.copy(phase = SynchronizePhase.Stopping) else s) *>
          handle.stop.succeed(())).unlessZIO(handle.stop.isDone)
      )
    )

  override def synchronizeStatus(): IO[ServiceIssue, SynchronizeStatus] =
    for {
      status      <- synchronizeStatusRef.get
      completions <- synchronizeCompletionsRef.get
      nowMillis   <- Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
    } yield status.copy(remainingSeconds = SynchronizeStatus.estimateRemainingSeconds(status, completions, nowMillis))

  override def reindexAll(): IO[ServiceIssue, Unit] = {
    // The positional index is not attached via withIndexFull because assigning a
    // position requires reading the current max — withIndexFull's extractor is pure.
    // Rebuild it by walking the medias collection and writing sequential positions.
    val rebuildPositional =
      collections.originalIdByPosition.readWrite { ops =>
        for {
          _ <- ops.ops.indexClear(collections.originalIdByPosition.name)
          _ <- collections.medias
                 .streamWithKeys()
                 .zipWithIndex
                 .runForeach { case ((originalId, _), idx) => ops.index(idx, originalId) }
        } yield ()
      }

    // daoMedia.location is a denormalized field used by the GEO index. It was
    // added after the initial schema and is only populated when a media is
    // written via the Media→DaoMedia transformer (which computes the derived
    // Media.location). Pre-existing DaoMedia rows therefore deserialize with
    // location = None and the GEO index ends up massively under-populated.
    // Walk every media, derive the effective location with the same precedence
    // as Media.location — userDefined → deducted → original.location → first
    // bag with a location — and rewrite the row whenever the stored value
    // drifts.
//    val rematerializeMediaLocations =
//      collections.medias
//        .streamWithKeys()
//        .mapZIO { case (originalId, daoMedia) =>
//          for {
//            maybeOriginal <- collections.originals.fetch(originalId)
//            bagLocation   <- ZIO
//                               .foreach(daoMedia.bagId)(bagId => collections.bags.fetch(bagId))
//                               .map(_.flatten.iterator.flatMap(_.location).nextOption())
//            computed       = daoMedia.userDefinedLocation
//                               .orElse(daoMedia.deductedLocation)
//                               .orElse(maybeOriginal.flatMap(_.location))
//                               .orElse(bagLocation)
//                               .filter(l => l.latitude.doubleValue != 0d && l.longitude.doubleValue != 0d)
//            changed       <- if (computed == daoMedia.location) ZIO.succeed(0)
//                             else
//                               collections.medias
//                                 .upsertOverwrite(originalId, daoMedia.copy(location = computed))
//                                 .as(1)
//          } yield changed
//        }
//        .runFold(0L)(_ + _)

    (//rematerializeMediaLocations
      //.tap(count => ZIO.logInfo(s"daoMedia.location rematerialized for $count medias")) *>
      collections.medias.rebuildIndexes() *>
      ZIO.logInfo("medias indexes rebuilt !") *>
      collections.originals.rebuildIndexes() *>
      ZIO.logInfo("originals indexes rebuilt !") *>
      collections.detectedFaces.rebuildIndexes() *>
      ZIO.logInfo("detectedFaces indexes rebuilt !") *>
      rebuildPositional *>
      ZIO.logInfo("originalIdByPosition index rebuilt !"))
      .logError("Reindex failed")
      .mapError(err => ServiceDatabaseIssue(s"Reindex failed: $err"))
      .unit
  }

  // -------------------------------------------------------------------------------------------------------------------

  private def camelTokenize(that: String): Array[String] = that.split("(?=[A-Z][^A-Z])|(?:(?<=[^A-Z])(?=[A-Z]+))")

  private def camelToKebabCase(that: String): String = camelTokenize(that).map(_.toLowerCase).mkString("-")

  @tailrec
  private def keywordApplyRewritings(input: String, rewritings: List[Rewriting]): String = {
    rewritings match {
      case Nil                                               => input
      // TODO rewriting.regex is not safe
      case (rewriting @ Rewriting(_, replacement)) :: remain => keywordApplyRewritings(rewriting.pattern.replaceAllIn(input, replacement), remain)
    }
  }

  def extractKeywords(sentence: String, rules: Option[KeywordRules]): Set[String] = {
    keywordApplyRewritings(sentence, rules.map(_.rewritings).getOrElse(Nil))
      .split("[- /,']+")
      .toList
      .filter(_.nonEmpty)
      // .filterNot(_.contains("'"))
      .flatMap(key => camelToKebabCase(key).split("-")) // TODO add dedicated option to rules ?
      .map(token => rules.flatMap(_.mappings.find(_.from == token.toLowerCase).map(_.to)).getOrElse(token))
      .flatMap(_.split("[- ]+"))
      .filter(_.trim.nonEmpty)
      .filterNot(_.matches("^[-0-9]+$"))                // TODO add option to rules to ignore standalone numbers
      .map(_.toLowerCase)
      .filter(key => rules.isEmpty || !rules.get.ignoring.contains(key))
      .toSet
  }

  override def keywordSentenceToKeywords(storeId: StoreId, sentence: String): IO[ServiceIssue, Set[Keyword]] = {
    for {
      mayBeRules <- keywordRulesGet(storeId)
      keywords    = extractKeywords(sentence, mayBeRules)
      // TODO add automatic keywords for year and month ?
    } yield keywords.map(Keyword.apply)
  }

  override def keywordList(storeId: StoreId): IO[ServiceIssue, Map[Keyword, Int]] = {
    // TODO first implementation - too slow but with low memory usage
    mediaList()
      .map(_.media)
      .filter(_.original.store.id == storeId)
      .map(media => (media.keywords.toList ++ media.bag.toList.flatMap(_.keywords)).groupMapReduce(_.text)(_ => 1)(_ + _))
      .runFold(Map.empty[Keyword, Int])((acc, curr) =>
        curr.foldLeft(acc) { case (res, (keyword, count)) =>
          res + (Keyword(keyword) -> (count + res.getOrElse(Keyword(keyword), 0)))
        }
      )
      .mapError(err => ServiceDatabaseIssue(s"Couldn't extract store keywords : $err"))
  }

  override def keywordDelete(storeId: StoreId, keyword: Keyword): IO[ServiceIssue, Unit] = {
    // TODO first implementation - too slow but with low memory usage
    mediaList()
      .map(_.media)
      .filter(_.original.store.id == storeId)
      .map(media => media.copy(keywords = media.keywords.filterNot(_.text == keyword.text)))
      .flatMap(media => ZStream.fromIterable(media.bag))
      .map(bag => bag.copy(keywords = bag.keywords.filterNot(_.text == keyword.text)))
      .tap(bag =>
        bagUpdate(
          bag.id,
          name = bag.name,
          description = bag.description,
          location = bag.location,
          timestamp = bag.timestamp,
          coverOriginalId = bag.originalId,
          publishedOn = bag.publishedOn,
          keywords = bag.keywords
        )
      )
      .runDrain
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete keyword : $err"))
  }

  override def keywordRulesList(): IO[ServiceIssue, Chunk[KeywordRules]] = {
    collections.keywordRules
      .stream()
      .mapZIO(r => ZIO.attempt(r.transformInto[KeywordRules]))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't collect keyword rules : $err"))
      .runCollect
  }

  override def keywordRulesGet(storeId: StoreId): IO[ServiceIssue, Option[KeywordRules]] = {
    collections.keywordRules
      .fetch(storeId)
      .flatMap(r => ZIO.attempt(r.map(_.transformInto[KeywordRules])))
      .mapError(err => ServiceDatabaseIssue(s"Couldn't get keyword rules : $err"))
  }

  override def keywordRulesUpsert(storeId: StoreId, rules: KeywordRules): IO[ServiceIssue, Unit] = {
    collections.keywordRules
      .upsert(storeId, _ => rules.transformInto[DaoKeywordRules])
      .mapError(err => ServiceDatabaseIssue(s"Couldn't create or update keyword rules : $err"))
      .unit
  }

  override def keywordRulesDelete(storeId: StoreId): IO[ServiceIssue, Unit] = {
    collections.keywordRules
      .delete(storeId)
      .mapError(err => ServiceDatabaseIssue(s"Couldn't delete keyword rule : $err"))
      .unit
  }

}

object MediaServiceLive {

  // -------------------------------------------------------------------------------------------------------------------
  def mapCodec[A, B](base: KeyCodec[A], to: A => B, from: B => A): KeyCodec[B] = new KeyCodec[B] {
    def encode(b: B): Array[Byte]                       = base.encode(from(b))
    def decode(b: ByteBuffer): Either[KeyCodecError, B] = base.decode(b).map(to)
    // Identical byte layout to the wrapped codec, so it keeps the same width and keyId.
    override def width: Option[Int]                     = base.width
    val keyId: KeyTypeId                                = base.keyId
  }

  given KeyCodec[OriginalId]  = mapCodec(summon[KeyCodec[UUID]], OriginalId.apply, _.asUUID)
  given KeyCodec[BagId]       = mapCodec(summon[KeyCodec[UUID]], BagId.apply, _.asUUID)
  given KeyCodec[StoreId]     = mapCodec(summon[KeyCodec[UUID]], StoreId.apply, _.asUUID)
  given KeyCodec[PortfolioId] = mapCodec(summon[KeyCodec[UUID]], PortfolioId.apply, _.asUUID)
  given KeyCodec[PersonId]    = mapCodec(summon[KeyCodec[ULID]], PersonId.apply, _.asULID)
  given KeyCodec[FaceId]      = mapCodec(summon[KeyCodec[ULID]], FaceId.apply, _.asULID)
  given KeyCodec[OwnerId]     = mapCodec(summon[KeyCodec[ULID]], OwnerId.apply, _.asULID)

  // -------------------------------------------------------------------------------------------------------------------
  private val originalsCollectionName            = "originals"
  private val statesCollectionName               = "states"
  private val bagsCollectionName                 = "bags"
  private val mediasCollectionName               = "medias"
  private val ownersCollectionName               = "owners"
  private val storesCollectionName               = "stores"
  private val keywordRulesCollectionName         = "keywordRules"
  private val classificationsCollectionName      = "classifications"
  private val detectedFacesCollectionName        = "detectedFaces"
  private val facesCollectionName                = "faces"
  private val detectedFaceFeaturesCollectionName = "detectedFaceFeatures"
  private val faceFeaturesCollectionName         = "faceFeatures"
  private val mediaFeaturesCollectionName        = "mediaFeatures"
  private val originalMediaFeaturesCollectionName = "originalMediaFeatures"
  private val mediaClustersCollectionName        = "mediaClusters"
  private val faceClustersCollectionName         = "faceClusters"
  private val captionsCollectionName             = "captions"
  private val objectsCollectionName              = "objects"
  private val miniaturesCollectionName           = "miniatures"
  private val normalizedCollectionName           = "normalized"
  private val personsCollectionName              = "persons"
  private val portfoliosCollectionName           = "portfolios"
  private val portfolioAssetsCollectionName      = "portfolioAssets"
  private val originalAliasesCollectionName      = "originalAliases"

  private val allCollections = List(
    originalsCollectionName,
    statesCollectionName,
    bagsCollectionName,
    mediasCollectionName,
    ownersCollectionName,
    storesCollectionName,
    keywordRulesCollectionName,
    classificationsCollectionName,
    detectedFacesCollectionName,
    facesCollectionName,
    detectedFaceFeaturesCollectionName,
    faceFeaturesCollectionName,
    mediaFeaturesCollectionName,
    originalMediaFeaturesCollectionName,
    mediaClustersCollectionName,
    faceClustersCollectionName,
    captionsCollectionName,
    objectsCollectionName,
    miniaturesCollectionName,
    normalizedCollectionName,
    personsCollectionName,
    portfoliosCollectionName,
    originalAliasesCollectionName
  )

  def setupMediaServiceDatabase(lmdb: LMDB): ZIO[Any, LMDBIssues, MediaServiceDatabase] = for {
    // ----------------------------------------------------------------------------------------
    // INDEXES
    indexOriginalIdByTimestamp <- lmdb.indexCreate[(Instant, OriginalId), OriginalId]("originalIdByTimestamp", false)
    indexOriginalIdByPosition  <- lmdb.indexCreate[Long, OriginalId]("originalIdByPosition", false)
    indexOriginalIdByBagId     <- lmdb.indexCreate[BagId, (Instant, OriginalId)]("originalIdByBagId", false)
    indexFaceIdByPersonId      <- lmdb.indexCreate[PersonId, (Instant, FaceId)]("faceIdByPersonId", false)
    indexOriginalIdByStoreId   <- lmdb.indexCreate[StoreId, OriginalId]("originalIdByStoreId", false)
    indexOriginalIdByLocation  <- lmdb.indexCreate[GEOTools.Location, OriginalId]("originalIdByLocation", false)
    indexOriginalIdByClusterId <- lmdb.indexCreate[Int, OriginalId]("originalIdByClusterId", false)
    indexFaceIdByClusterId     <- lmdb.indexCreate[Int, FaceId]("faceIdByClusterId", false)

    // ----------------------------------------------------------------------------------------
    // COLLECTIONS
    // Indexes are attached with `withDeclaredIndex`: the write path is the same as `withIndexFull`,
    // and the declared field paths are persisted in the index metadata so the zio-lmdb SQL engine
    // can serve WHERE/ORDER BY from the indexes. The declared paths must mirror the accessors.
    collectionOriginals            <- lmdb
                                        .collectionCreate[OriginalId, DaoOriginal](originalsCollectionName, false)
                                        .flatMap(
                                          _.withDeclaredIndex(indexOriginalIdByStoreId)(
                                            from = IdxKey.of(IdxKey.field("storeId")((_, original: DaoOriginal) => original.storeId)),
                                            to = IdxKey.of(IdxKey.primaryKey)
                                          )
                                        )
    collectionStates               <- lmdb
                                        .collectionCreate[OriginalId, DaoState](statesCollectionName, false)
    collectionBags                 <- lmdb
                                        .collectionCreate[BagId, DaoBag](bagsCollectionName, false)
    collectionMedias               <- lmdb
                                        .collectionCreate[OriginalId, DaoMedia](mediasCollectionName, false)
                                        .flatMap(
                                          _.withDeclaredIndex(indexOriginalIdByBagId)(
                                            from = IdxKey.of(IdxKey.fieldOpt("bagId")((_, media: DaoMedia) => media.bagId)),
                                            to = IdxKey.tuple(IdxKey.field("timestamp")((_, media: DaoMedia) => media.timestamp.toInstant), IdxKey.primaryKey)
                                          )
                                        )
                                        .flatMap(
                                          _.withDeclaredIndex(indexOriginalIdByTimestamp)(
                                            from = IdxKey.tuple(IdxKey.field("timestamp")((_, media: DaoMedia) => media.timestamp.toInstant), IdxKey.primaryKey),
                                            to = IdxKey.of(IdxKey.primaryKey)
                                          )
                                        )
                                        .map(
                                          // geo keys have no declarative planner support yet — kept as an opaque extractor
                                          _.withIndexFull(indexOriginalIdByLocation)((id, media) => media.location.map(l => GEOTools.Location(l.latitude.doubleValue, l.longitude.doubleValue) -> id).toList)
                                        )
    collectionOwners               <- lmdb.collectionCreate[OwnerId, DaoOwner](ownersCollectionName, false)
    collectionStores               <- lmdb.collectionCreate[StoreId, DaoStore](storesCollectionName, false)
    collectionKeywordRules         <- lmdb.collectionCreate[StoreId, DaoKeywordRules](keywordRulesCollectionName, false)
    collectionClassifications      <- lmdb.collectionCreate[OriginalId, DaoOriginalClassifications](classificationsCollectionName, false)
    collectionDetectedFaces        <- lmdb
                                        .collectionCreate[FaceId, DaoDetectedFace](detectedFacesCollectionName, false)
                                        .flatMap(
                                          _.withDeclaredIndex(indexFaceIdByPersonId)(
                                            from = IdxKey.of(
                                              IdxKey.coalesce("identifiedPersonId", "inferredIdentifiedPersonId")((_, face: DaoDetectedFace) =>
                                                face.identifiedPersonId.orElse(face.inferredIdentifiedPersonId)
                                              )
                                            ),
                                            to = IdxKey.tuple(IdxKey.field("timestamp")((_, face: DaoDetectedFace) => face.timestamp.toInstant), IdxKey.primaryKey)
                                          )
                                        )
    collectionOriginalFoundFaces   <- lmdb.collectionCreate[OriginalId, DaoOriginalFaces](facesCollectionName, false)
    collectionFaceFeatures         <- lmdb.collectionCreate[FaceId, DaoFaceFeatures](detectedFaceFeaturesCollectionName, false)
    collectionOriginalFaceFeatures <- lmdb.collectionCreate[OriginalId, DaoOriginalFaceFeatures](faceFeaturesCollectionName, false)
    collectionMediaFeatures        <- lmdb.collectionCreate[OriginalId, DaoMediaFeatures](mediaFeaturesCollectionName, false)
    collectionOriginalMediaFeatures <- lmdb.collectionCreate[OriginalId, DaoOriginalMediaFeatures](originalMediaFeaturesCollectionName, false)
    collectionMediaClusters        <- lmdb
                                        .collectionCreate[OriginalId, DaoMediaCluster](mediaClustersCollectionName, false)
                                        .flatMap(
                                          _.withDeclaredIndex(indexOriginalIdByClusterId)(
                                            from = IdxKey.of(IdxKey.field("clusterId")((_, cluster: DaoMediaCluster) => cluster.clusterId)),
                                            to = IdxKey.of(IdxKey.primaryKey)
                                          )
                                        )
    collectionFaceClusters         <- lmdb
                                        .collectionCreate[FaceId, DaoFaceCluster](faceClustersCollectionName, false)
                                        .flatMap(
                                          _.withDeclaredIndex(indexFaceIdByClusterId)(
                                            from = IdxKey.of(IdxKey.field("clusterId")((_, cluster: DaoFaceCluster) => cluster.clusterId)),
                                            to = IdxKey.of(IdxKey.primaryKey)
                                          )
                                        )
    collectionCaptions             <- lmdb.collectionCreate[OriginalId, DaoOriginalCaption](captionsCollectionName, false)
    collectionObjects              <- lmdb.collectionCreate[OriginalId, DaoOriginalDetectedObjects](objectsCollectionName, false)
    collectionMiniatures           <- lmdb.collectionCreate[OriginalId, DaoOriginalMiniatures](miniaturesCollectionName, false)
    collectionNormalized           <- lmdb.collectionCreate[OriginalId, DaoOriginalNormalized](normalizedCollectionName, false)
    collectionPersons              <- lmdb.collectionCreate[PersonId, DaoPerson](personsCollectionName, false)
    collectionPortfolios           <- lmdb.collectionCreate[PortfolioId, DaoPortfolio](portfoliosCollectionName, false)
    collectionPortfolioAssets      <- lmdb.multiCreate[PortfolioId, DaoAsset](portfolioAssetsCollectionName, false)
    collectionOriginalAliases      <- lmdb.collectionCreate[OriginalId, DaoOriginalAlias](originalAliasesCollectionName, false)
    collections                     = MediaServiceDatabase(
                                        originalIdByTimestamp = indexOriginalIdByTimestamp,
                                        originalIdByPosition = indexOriginalIdByPosition,
                                        originalIdByBagId = indexOriginalIdByBagId,
                                        faceIdByPersonId = indexFaceIdByPersonId,
                                        originalIdByStoreId = indexOriginalIdByStoreId,
                                        originalIdByLocation = indexOriginalIdByLocation,
                                        originalIdByClusterId = indexOriginalIdByClusterId,
                                        faceIdByClusterId = indexFaceIdByClusterId,
                                        originals = collectionOriginals,
                                        states = collectionStates,
                                        bags = collectionBags,
                                        medias = collectionMedias,
                                        owners = collectionOwners,
                                        stores = collectionStores,
                                        keywordRules = collectionKeywordRules,
                                        classifications = collectionClassifications,
                                        detectedFaces = collectionDetectedFaces,
                                        originalFaces = collectionOriginalFoundFaces,
                                        faceFeatures = collectionFaceFeatures,
                                        originalFaceFeatures = collectionOriginalFaceFeatures,
                                        mediaFeatures = collectionMediaFeatures,
                                        originalMediaFeatures = collectionOriginalMediaFeatures,
                                        mediaClusters = collectionMediaClusters,
                                        faceClusters = collectionFaceClusters,
                                        captions = collectionCaptions,
                                        objects = collectionObjects,
                                        miniatures = collectionMiniatures,
                                        normalized = collectionNormalized,
                                        persons = collectionPersons,
                                        portfolios = collectionPortfolios,
                                        portfolioAssets = collectionPortfolioAssets,
                                        originalAliases = collectionOriginalAliases
                                      )
  } yield collections

  def setupProcessors() = for {
    facesProcessor          <- FacesProcessor.allocate().memoize
    featuresProcessor       <- FaceFeaturesProcessor.allocate().memoize
    mediaFeaturesProcessor  <- MediaFeaturesProcessor.allocate().memoize
    objectsProcessor        <- ObjectsDetectionProcessor.allocate().memoize
    geoPlaceResolver        <- GeoPlaceResolver.allocate().memoize
    captionProcessor        <- CaptionProcessor.allocate().memoize
    processors               = MediaServiceProcessors(
                                 faces = facesProcessor,
                                 faceFeatures = featuresProcessor,
                                 mediaFeatures = mediaFeaturesProcessor,
                                 objects = objectsProcessor,
                                 geoPlace = geoPlaceResolver,
                                 caption = captionProcessor
                               )

  } yield processors

  // Backfill the positional index on first run after upgrade: if it's empty but
  // medias exist, walk them once and assign sequential positions. After this,
  // new medias get appended on creation by assignNextPosition.
  private def backfillPositionalIndex(collections: MediaServiceDatabase): IO[LMDBIssues, Unit] = {
    collections.originalIdByPosition.readWrite { ops =>
      ops.head().flatMap {
        case Some(_) => ZIO.unit
        case None    =>
          collections.medias
            .streamWithKeys()
            .zipWithIndex
            .runForeach { case ((originalId, _), idx) => ops.index(idx, originalId) }
      }
    }.unit
  }

  /** A cached file path re-based onto the cache directory : what follows `<any>` in
    * `<any>/<storeId>/originals-cache/<originalId>/<file>` or `<any>/<storeId>/faces-cache/<file>` is kept. Any other
    * path is returned unchanged.
    */
  def rebaseCachePath(cacheDirectory: java.nio.file.Path, stored: java.nio.file.Path): java.nio.file.Path = {
    val count  = stored.getNameCount
    val marker = (0 until count).lastIndexWhere { i =>
      val name = stored.getName(i).toString
      name == "originals-cache" || name == "faces-cache"
    }
    if (marker < 1 || marker == count - 1) stored
    else cacheDirectory.resolve(stored.subpath(marker - 1, count))
  }

  def setup(lmdb: LMDB, search: SearchService): IO[LMDBIssues | CoreIssue, MediaService] = for {
    _                          <- ZIO.foreachDiscard(allCollections)(col => lmdb.collectionAllocate(col).ignore)
    mediaServiceDatabase       <- setupMediaServiceDatabase(lmdb)
    _                          <- backfillPositionalIndex(mediaServiceDatabase)
    processors                 <- setupProcessors()
    cacheDirectory             <- CacheDataConfig.config.map(config => java.nio.file.Path.of(config.directory))
    // Background warm-up: downloads the missing GeoNames files then loads them. `geoPlace` is
    // memoized, so whoever needs places meanwhile waits on this same allocation.
    _                          <- processors.geoPlace.ignoreLogged.forkDaemon
    synchronizeStatusReference <- Ref.make(SynchronizeStatus.empty)
    synchronizeCompletionsRef  <- Ref.make(Chunk.empty[Long])
    synchronizeRunReference    <- Ref.Synchronized.make(Option.empty[SynchronizeRunHandle])
  } yield new MediaServiceLive(
    lmdb,
    search,
    mediaServiceDatabase,
    processors,
    cacheDirectory,
    // ------------------------
    synchronizeStatusReference,
    synchronizeCompletionsRef,
    synchronizeRunReference
  )

  // -------------------------------------------------------------------------------------------------------------------

}
