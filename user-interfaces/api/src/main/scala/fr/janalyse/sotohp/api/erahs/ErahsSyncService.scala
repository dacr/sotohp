package fr.janalyse.sotohp.api.erahs

import fr.janalyse.sotohp.api.{ApiConfig, AssetImaging, ErahsConfig, EventBusService}
import fr.janalyse.sotohp.api.protocol.{ApiErahsPublication, ApiEvent, ApiEventAction}
import fr.janalyse.sotohp.core.LogContext
import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.MediaService
import fr.janalyse.sotohp.service.MediaServiceLive.given
import sttp.client4.httpclient.zio.HttpClientZioBackend
import zio.*
import zio.lmdb.{LMDB, LMDBCollection}
import zio.lmdb.json.LMDBCodecJson
import zio.lmdb.schema.LMDBSchema
import zio.stream.ZStream

import java.time.{Instant, OffsetDateTime, ZoneOffset}

/** Portfolios mirrored as erahs albums (one-way, sotohp => erahs).
  *
  * A portfolio is published on demand (`publish`) : an erahs album is created with the portfolio name as
  * title and its description as summary. From then on, any change of the portfolio (asset added, removed,
  * re-cropped or re-described, portfolio renamed...) brings the album back in step, automatically : every
  * portfolio mutation already publishes a "portfolio" event on the EventBusService, which this service
  * listens to, then syncs the touched portfolios a few seconds later (changes made in a row are synced
  * once).
  *
  * The album mirrors the portfolio : same photos in the same order (oldest first, as served by
  * MediaService.portfolioGet), each with its asset description. Photos are rendered from the original :
  * turned upright as sotohp shows them, cropped to the asset selected box, scaled down to
  * `maxImageSize`, encoded as JPEG without any metadata (erahs strips it anyway); the shooting date and location
  * sotohp knows (corrected or deduced) are given along, and set again on the album photos when they change. A crop change makes a
  * new picture (the old one is deleted). Videos are not published, erahs only takes pictures. Changes
  * done on the erahs side are overwritten on the next sync (pictures deleted there are uploaded again,
  * extra ones are deleted, the order is restored); a publication deleted on erahs unlinks the portfolio.
  */
trait ErahsSyncService {
  def status(portfolioId: PortfolioId): Task[ApiErahsPublication]

  /** Creates the erahs album when the portfolio has none yet, then syncs it in the background. */
  def publish(portfolioId: PortfolioId): Task[ApiErahsPublication]

  /** Syncs again an already published portfolio, in the background (repair). */
  def resync(portfolioId: PortfolioId): Task[ApiErahsPublication]

  /** Deletes the erahs album and forgets it. */
  def remove(portfolioId: PortfolioId): Task[Unit]
}

object ErahsSyncService {

  def status(portfolioId: PortfolioId): ZIO[ErahsSyncService, Throwable, ApiErahsPublication]  = ZIO.serviceWithZIO(_.status(portfolioId))
  def publish(portfolioId: PortfolioId): ZIO[ErahsSyncService, Throwable, ApiErahsPublication] = ZIO.serviceWithZIO(_.publish(portfolioId))
  def resync(portfolioId: PortfolioId): ZIO[ErahsSyncService, Throwable, ApiErahsPublication]  = ZIO.serviceWithZIO(_.resync(portfolioId))
  def remove(portfolioId: PortfolioId): ZIO[ErahsSyncService, Throwable, Unit]                 = ZIO.serviceWithZIO(_.remove(portfolioId))

  private val collectionName = "erahsPublications"

  /** Changes made within this delay are synced together. */
  private val debounce = 3.seconds

  val live: ZLayer[LMDB & MediaService & EventBusService, Throwable, ErahsSyncService] =
    ZLayer.scoped {
      for {
        config     <- ApiConfig.config.map(_.erahs)
        lmdb       <- ZIO.service[LMDB]
        media      <- ZIO.service[MediaService]
        bus        <- ZIO.service[EventBusService]
        collection <- lmdb.collectionCreate[PortfolioId, DaoErahsPublication](collectionName, false).mapError(err => Exception(s"Couldn't create $collectionName collection : $err"))
        backend    <- HttpClientZioBackend.scoped()
        client      = config.token.map(_.trim).filter(_.nonEmpty).map(token => ErahsClient(config.url, token, backend))
        queue      <- Queue.unbounded[PortfolioId]
        pending    <- Ref.make(Set.empty[PortfolioId])
        service     = ErahsSyncServiceLive(config, client, collection, media, bus, queue, pending)
        _          <- ZIO.logInfo("erahs portfolio publication") @@ LogContext.kv("enabled" -> client.isDefined, "url" -> config.url)
        _          <- ZIO.when(client.isDefined) {
                        // subscribed before the worker starts, so no change is missed
                        bus.events
                          .collect { case ApiEvent("portfolio", Some(id), _) => id }
                          .mapZIO(id => ZIO.attempt(PortfolioId(java.util.UUID.fromString(id))).option)
                          .collectSome
                          .mapZIO(service.enqueue)
                          .runDrain
                          .forkScoped *>
                          ZStream
                            .fromQueue(queue)
                            .groupedWithin(1000, debounce)
                            .mapZIO(ids => ZIO.foreachDiscard(ids.distinct)(service.sync))
                            .runDrain
                            .forkScoped
                      }
      } yield service
    }
}

class ErahsNotConfigured extends Exception("erahs publication is not configured : set PHOTOS_ERAHS_TOKEN to an erahs API token")

case class DaoErahsItem(
  assetKey: String, // which asset this picture renders : originalId + crop box, see assetKeyOf
  name: String      // the picture name erahs gave it
) derives LMDBCodecJson, LMDBSchema

case class DaoErahsPublication(
  publicationId: String,
  items: List[DaoErahsItem],
  published: Boolean,
  skippedCount: Int,       // assets which can't be published (videos)
  lastSyncAt: Option[Long], // epoch millis
  lastError: Option[String]
) derives LMDBCodecJson, LMDBSchema

class ErahsSyncServiceLive(
  config: ErahsConfig,
  client: Option[ErahsClient],
  collection: LMDBCollection[PortfolioId, DaoErahsPublication],
  media: MediaService,
  bus: EventBusService,
  queue: Queue[PortfolioId],
  pending: Ref[Set[PortfolioId]]
) extends ErahsSyncService {

  private def erahs: Task[ErahsClient] = ZIO.fromOption(client).orElseFail(ErahsNotConfigured())

  private def fetch(portfolioId: PortfolioId): Task[Option[DaoErahsPublication]] =
    collection.fetch(portfolioId).mapError(err => Exception(s"Couldn't fetch erahs publication : $err"))

  /** Saves the outcome of a sync, unless the publication was removed or replaced meanwhile. */
  private def saveIfStillLinked(portfolioId: PortfolioId, dao: DaoErahsPublication): Task[Unit] =
    collection
      .update(portfolioId, current => if (current.publicationId == dao.publicationId) dao else current)
      .mapError(err => Exception(s"Couldn't save erahs publication : $err"))
      .unit

  private def changed(portfolioId: PortfolioId): UIO[Unit] =
    bus.publish(ApiEvent("erahs", Some(portfolioId.toString), ApiEventAction.updated))

  // the "erahs" event lets the open pages show the sync as pending
  def enqueue(portfolioId: PortfolioId): UIO[Unit] =
    pending.update(_ + portfolioId) *> queue.offer(portfolioId) *> changed(portfolioId)

  private def statusOf(portfolioId: PortfolioId, dao: Option[DaoErahsPublication], syncing: Boolean): ApiErahsPublication =
    ApiErahsPublication(
      configured = client.isDefined,
      publicationId = dao.map(_.publicationId),
      url = for { c <- client; d <- dao } yield c.publicationUrl(d.publicationId),
      published = dao.exists(_.published),
      itemCount = dao.map(_.items.size).getOrElse(0),
      skippedCount = dao.map(_.skippedCount).getOrElse(0),
      syncing = syncing,
      lastSyncAt = dao.flatMap(_.lastSyncAt).map(ms => OffsetDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC)),
      lastError = dao.flatMap(_.lastError)
    )

  override def status(portfolioId: PortfolioId): Task[ApiErahsPublication] =
    for {
      dao     <- fetch(portfolioId)
      syncing <- pending.get.map(_.contains(portfolioId))
    } yield statusOf(portfolioId, dao, syncing && dao.isDefined)

  override def publish(portfolioId: PortfolioId): Task[ApiErahsPublication] =
    for {
      client    <- erahs
      existing  <- fetch(portfolioId)
      _         <- ZIO.when(existing.isEmpty) {
                     for {
                       portfolio   <- media.portfolioGet(portfolioId).mapError(err => Exception(s"Couldn't get portfolio : $err")).someOrFail(java.util.NoSuchElementException("Couldn't find portfolio"))
                       publication <- client.createAlbum(portfolio.name.text, portfolio.description.map(_.text).getOrElse(""))
                       dao          = DaoErahsPublication(publication.id, Nil, published = false, skippedCount = 0, lastSyncAt = None, lastError = None)
                       _           <- collection.upsert(portfolioId, _ => dao).mapError(err => Exception(s"Couldn't save erahs publication : $err"))
                       _           <- ZIO.logInfo("erahs album created") @@ LogContext.kv("portfolioName" -> portfolio.name.text, "publicationId" -> publication.id)
                     } yield ()
                   }
      _         <- enqueue(portfolioId)
      status    <- status(portfolioId)
    } yield status

  override def resync(portfolioId: PortfolioId): Task[ApiErahsPublication] =
    for {
      _      <- erahs
      _      <- fetch(portfolioId).someOrFail(java.util.NoSuchElementException("This portfolio is not published on erahs"))
      _      <- enqueue(portfolioId)
      status <- status(portfolioId)
    } yield status

  override def remove(portfolioId: PortfolioId): Task[Unit] =
    for {
      client <- erahs
      dao    <- fetch(portfolioId)
      _      <- ZIO.foreachDiscard(dao) { dao =>
                  client
                    .delete(dao.publicationId)
                    .catchSome { case e: ErahsError if e.isNotFound => ZIO.unit } *>
                    collection.delete(portfolioId).mapError(err => Exception(s"Couldn't forget erahs publication : $err")) *>
                    (ZIO.logInfo("erahs album deleted") @@ LogContext.kv("portfolioId" -> portfolioId.toString, "publicationId" -> dao.publicationId))
                }
      _      <- changed(portfolioId)
    } yield ()

  // -------------------------------------------------------------------------------------------------------------------

  /** Brings the erahs album of a portfolio in step with it; does nothing for a portfolio not published. Never fails :
    * the error is kept in the publication status.
    */
  def sync(portfolioId: PortfolioId): UIO[Unit] = {
    val run = for {
      client <- erahs
      dao    <- fetch(portfolioId)
      _      <- ZIO.foreachDiscard(dao)(dao => syncPublication(client, portfolioId, dao))
    } yield ()
    // removed from pending before running, so that a change made during the sync queues another one
    pending.update(_ - portfolioId) *>
      run.catchAll(err => ZIO.logError(s"erahs sync failed : ${err.getMessage}")) *>
      changed(portfolioId)
  }

  private def syncPublication(client: ErahsClient, portfolioId: PortfolioId, initial: DaoErahsPublication): Task[Unit] = {
    val publicationId = initial.publicationId
    val logContext    = LogContext.kv("portfolioId" -> portfolioId.toString, "publicationId" -> publicationId)
    def failed(err: Throwable) = {
      val message = err match {
        case e: ErahsError if e.isUnauthorized => "erahs refused the token (expired or revoked?) : create a new one on its profile page and set PHOTOS_ERAHS_TOKEN"
        case e                                 => Option(e.getMessage).getOrElse(e.toString)
      }
      (ZIO.logWarning(s"erahs sync failed : $message") @@ logContext) *>
        fetch(portfolioId).flatMap(ZIO.foreachDiscard(_)(current => saveIfStillLinked(portfolioId, current.copy(lastError = Some(message)))))
    }

    val run = for {
      maybePortfolio <- media.portfolioGet(portfolioId).mapError(err => Exception(s"Couldn't get portfolio : $err"))
      remote         <- client.get(publicationId).map(Some(_)).catchSome { case e: ErahsError if e.isNotFound => ZIO.none }
      _              <- (maybePortfolio, remote) match {
                          case (_, None)                    =>
                            // deleted on the erahs side : the portfolio is no longer published
                            collection.delete(portfolioId).mapError(err => Exception(s"Couldn't forget erahs publication : $err")) *>
                              (ZIO.logInfo("erahs album deleted on the erahs side, portfolio unlinked") @@ logContext)
                          case (None, Some(_))              =>
                            // portfolio deleted in sotohp : the album goes away with it
                            client.delete(publicationId) *>
                              collection.delete(portfolioId).mapError(err => Exception(s"Couldn't forget erahs publication : $err")) *>
                              (ZIO.logInfo("portfolio deleted, erahs album deleted") @@ logContext)
                          case (Some(portfolio), Some(pub)) =>
                            mirror(client, portfolioId, portfolio, pub, initial) @@ logContext
                        }
    } yield ()
    run.catchAll(failed)
  }

  private def mirror(client: ErahsClient, portfolioId: PortfolioId, portfolio: Portfolio, remote: ErahsPublication, initial: DaoErahsPublication): Task[Unit] = {
    val publicationId = remote.id
    for {
      originals    <- ZIO.foreach(portfolio.assets.map(_.originalId).distinct)(id => media.mediaGet(id).map(found => id -> found.map(_.media))).map(_.toMap).mapError(err => Exception(s"Couldn't get medias : $err"))
      publishable   = portfolio.assets.filter(asset => originals.get(asset.originalId).flatten.exists(_.original.kind == MediaKind.Photo))
      wantedKeys    = publishable.map(assetKeyOf).toSet
      remoteNames   = remote.items.map(_.name).toSet
      // pictures deleted on the erahs side get uploaded again, the ones of removed or re-cropped assets are dropped ;
      // the keys stored with the decimal commas of a French locale are read in the decimal-point form
      storedItems   = initial.items.map(item => item.copy(assetKey = AssetImaging.normalizedAssetKey(item.assetKey)))
      known         = storedItems.filter(item => remoteNames(item.name) && wantedKeys(item.assetKey)).groupBy(_.assetKey).view.mapValues(_.head).toMap
      missing       = publishable.filterNot(asset => known.contains(assetKeyOf(asset))).distinctBy(assetKeyOf)
      uploaded     <- ZIO.foldLeft(missing)(known) { (acc, asset) =>
                        for {
                          media  = originals(asset.originalId).get
                          jpeg  <- render(media, asset.selectedBox)
                          item  <- client.upload(publicationId, fileNameOf(media.original), jpeg, takenAtOf(media), positionOf(media))
                          now    = acc + (assetKeyOf(asset) -> DaoErahsItem(assetKeyOf(asset), item.name))
                          // saved along, so that an interrupted sync does not upload them again
                          _     <- saveIfStillLinked(portfolioId, initial.copy(items = now.values.toList))
                        } yield now
                      }
      ordered       = publishable.map(assetKeyOf).distinct.flatMap(uploaded.get)
      descriptions  = publishable.map(asset => assetKeyOf(asset) -> asset.description.map(_.text.trim.take(2000)).getOrElse("")).toMap
      // shooting dates and positions as sotohp knows them (user corrections, deduced locations), not the EXIF ones
      medias        = publishable.map(asset => assetKeyOf(asset) -> originals(asset.originalId).get).toMap
      wantedItems   = ordered.map { item =>
                        val media = medias(item.assetKey)
                        ErahsItem(item.name, descriptions.getOrElse(item.assetKey, ""), takenAtOf(media), positionOf(media))
                      }
      title         = portfolio.name.text.trim.take(200)
      summary       = portfolio.description.map(_.text).getOrElse("").take(5000)
      current      <- if (missing.isEmpty) ZIO.succeed(remote) else client.get(publicationId)
      currentItems  = current.items.map(i => i.name -> i).toMap
      // erahs keeps a date or position when none is given : only the known ones are compared
      metadataInStep = wantedItems.forall(wanted =>
                         wanted.takenAt.forall(at => currentItems.get(wanted.name).flatMap(_.takenAt).contains(at)) &&
                           wanted.position.forall(p => current.positions.get(wanted.name).contains(p))
                       )
      inStep        = current.title == title && current.summary == summary && metadataInStep &&
                        current.items.map(i => (i.name, i.description)) == wantedItems.map(i => (i.name, i.description))
      _            <- client.update(publicationId, title, summary, wantedItems).unless(inStep)
      // an empty album can't stay published on erahs
      wantPublished = wantedItems.nonEmpty
      _            <- client.setPublished(publicationId, wantPublished).when(current.published != wantPublished)
      skipped       = portfolio.assets.size - publishable.size
      _            <- saveIfStillLinked(
                        portfolioId,
                        DaoErahsPublication(publicationId, ordered, wantPublished, skipped, lastSyncAt = Some(java.lang.System.currentTimeMillis()), lastError = None)
                      )
      removed       = initial.items.count(item => !ordered.exists(_.name == item.name))
      _            <- ZIO.logInfo("erahs album synced").when(missing.nonEmpty || !inStep) @@
                        LogContext.kv("portfolioName" -> portfolio.name.text, "uploaded" -> missing.size, "removed" -> removed, "items" -> ordered.size, "skipped" -> skipped)
    } yield ()
  }

  // -------------------------------------------------------------------------------------------------------------------

  /** An asset as erahs knows it : a picture of an original, cropped or not. */
  private def assetKeyOf(asset: Asset): String =
    AssetImaging.validBox(asset.selectedBox) match {
      case Some(_) => s"${asset.originalId.asString}:${AssetImaging.boxSignature(asset.selectedBox)}"
      case None    => asset.originalId.asString
    }

  private val takenAtFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

  /** The shooting date (corrected, else the camera's, else the bag's), in the photo's local time; never the file date. */
  private def takenAtOf(media: Media): Option[String] =
    media.shootDateTime
      .orElse(media.original.cameraShootDateTime)
      .orElse(media.bag.flatMap(_.timestamp))
      .map(_.offsetDateTime.toLocalDateTime.format(takenAtFormat))

  /** The effective location : user-defined, deduced, the camera's or the bag's. */
  private def positionOf(media: Media): Option[ErahsPosition] =
    media.location.map(l => ErahsPosition(l.latitude.doubleValue, l.longitude.doubleValue, l.altitude.map(_.value)))

  private def fileNameOf(original: Original): String = {
    val name = original.mediaPath.path.getFileName.toString
    val dot  = name.lastIndexOf('.')
    s"${if (dot > 0) name.take(dot) else name}.jpg"
  }

  /** The photo as sotohp shows it (see AssetImaging), rendered from the original at full resolution then scaled down. */
  private def render(media: Media, box: Option[BoundingBox]): Task[Array[Byte]] =
    ZIO.attemptBlocking {
      val original = media.original
      val upright  = BasicImaging.rotate(BasicImaging.load(original.absoluteMediaPath), AssetImaging.degreesOf(original.orientation).toDouble)
      val max      = config.maxImageSize.max(320)
      AssetImaging.toJpeg(AssetImaging.render(upright, box, AssetImaging.extraRotationDegrees(media), max, max), 0.9f)
    }
}
