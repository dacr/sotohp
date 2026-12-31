package fr.janalyse.sotohp.api

import com.typesafe.config.ConfigFactory
import fr.janalyse.sotohp.search.SearchService
import zio.*
import fr.janalyse.sotohp.core.LogContext
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
import sttp.apispec.openapi.Info
import sttp.model.{Header, MediaType, StatusCode}
import sttp.tapir.generic.auto.*
import sttp.tapir.json.jsoniter.*
import sttp.tapir.server.ziohttp.ZioHttpInterpreter
import sttp.tapir.swagger.bundle.SwaggerInterpreter
import sttp.tapir.ztapir.*
import zio.logging.{ConsoleLoggerConfig, consoleLogger}
import fr.janalyse.sotohp.service.{MediaService, MediaTuple, ServiceStreamIssue}
import fr.janalyse.sotohp.api.protocol.*
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.api.protocol.{ApiPersonCreate, ApiPersonUpdate}
import fr.janalyse.sotohp.api.security.{InvalidNewPin, PinIssue, SecureEndpoints, SecurityService, TooManyAttempts, UserContext, WriteLockDisabled, WriteLockIssue, WriteLockService, WriteLockToken, WrongPin}
import fr.janalyse.sotohp.api.erahs.ErahsSyncService
import wvlet.airframe.ulid.ULID
import fr.janalyse.sotohp.service.model.SynchronizeAction
import fr.janalyse.sotohp.service.model.SynchronizeAction.Start
import sttp.capabilities.zio.ZioStreams
import sttp.model.headers.CacheDirective
import sttp.tapir.{Codec, CodecFormat, EndpointInput, EndpointOutput, Schema}
import sttp.tapir.files.{staticFilesServerEndpoints, FilesOptions}
import zio.config.typesafe.TypesafeConfigProvider
import zio.http.Server
import zio.lmdb.LMDB

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.FiniteDuration
import io.scalaland.chimney.dsl.*
import sttp.tapir.Codec.PlainCodec
import zio.http.Server.Config.ResponseCompressionConfig
import zio.stream.{ZPipeline, ZStream}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.OffsetDateTime
import java.util.UUID

object ApiApp extends ZIOAppDefault {

  type ApiEnv = MediaService & SearchService & SecurityService & EventBusService & ErahsSyncService & WriteLockService & OperationsRunner

  // -------------------------------------------------------------------------------------------------------------------

  case object NdJson extends CodecFormat {
    override val mediaType: MediaType = MediaType.parse("application/x-ndjson").toOption.get
    override def toString: String     = "ndjson"
  }

  case object EventStream extends CodecFormat {
    override val mediaType: MediaType = MediaType.parse("text/event-stream").toOption.get
    override def toString: String     = "event-stream"
  }

  // -------------------------------------------------------------------------------------------------------------------

  val configProvider      = TypesafeConfigProvider.fromTypesafeConfig(com.typesafe.config.ConfigFactory.load())
  val configProviderLayer = Runtime.setConfigProvider(configProvider)

  override val bootstrap: ZLayer[ZIOAppArgs, Any, Any] = {
    // The logger configuration is explicitly read through the typesafe provider : the bootstrap layers are built
    // concurrently, so relying on configProviderLayer would silently fall back to the default format (no annotations)
    val loggingLayer =
      Runtime.removeDefaultLoggers >>>
        ZLayer.fromZIO(ZIO.withConfigProvider(configProvider)(ConsoleLoggerConfig.load())).flatMap(env => consoleLogger(env.get))

    loggingLayer
      ++ configProviderLayer
      ++ Runtime.enableAutoBlockingExecutor // TODO identify where some blocking operation markers have been forgotten
  }

  // -------------------------------------------------------------------------------------------------------------------
  val userAgent = header[Option[String]]("User-Agent").schema(_.hidden(true))

  val statusForApiInvalidRequestError = oneOfVariant(StatusCode.BadRequest, jsonBody[ApiInvalidOrMissingInput].description("Invalid identifier provided"))
  val statusForApiInternalError       = oneOfVariant(StatusCode.InternalServerError, jsonBody[ApiInternalError].description("Something went wrong with the backend"))
  val statusForApiResourceNotFound    = oneOfVariant(StatusCode.NotFound, jsonBody[ApiResourceNotFound].description("Couldn't find the request resource"))

  // -------------------------------------------------------------------------------------------------------------------
  val systemEndpoint                           = endpoint.in("api").in("system").tag("System")
  val adminEndpoint                            = endpoint.in("api").in("admin").tag("Admin")
  def stateEndpoint(plurial: Boolean = false)  = endpoint.in("api").in("state" + (if (plurial) "s" else "")).tag("State")
  def mediaEndpoint(plurial: Boolean = false)  = endpoint.in("api").in("media" + (if (plurial) "s" else "")).tag("Media")
  def storeEndpoint(plurial: Boolean = false)  = endpoint.in("api").in("store" + (if (plurial) "s" else "")).tag("Store")
  def ownerEndpoint(plurial: Boolean = false)  = endpoint.in("api").in("owner" + (if (plurial) "s" else "")).tag("Owner")
  def personEndpoint(plurial: Boolean = false) = endpoint.in("api").in("person" + (if (plurial) "s" else "")).tag("Person")
  def bagEndpoint(plurial: Boolean = false)    = endpoint.in("api").in("bag" + (if (plurial) "s" else "")).tag("Bag")
  def faceEndpoint(plurial: Boolean = false)   = endpoint.in("api").in("face" + (if (plurial) "s" else "")).tag("Face")
  def portfolioEndpoint(plurial: Boolean = false) = endpoint.in("api").in("portfolio" + (if (plurial) "s" else "")).tag("Portfolio")

  // -------------------------------------------------------------------------------------------------------------------
  // Secure endpoint bases with optional bearer authentication
  // When auth is disabled, endpoints work without token; when enabled, token is validated

  def securityError: EndpointOutput[ApiIssue] =
    oneOf[ApiIssue](
      oneOfVariant(
        StatusCode.Unauthorized,
        jsonBody[ApiSecurityError]
          .map(e => e: ApiIssue) {
            case e: ApiSecurityError => e
            case _                   => ApiSecurityError("Unknown security error")
          }
          .description("Authentication failed")
      ),
      oneOfVariant(
        StatusCode.Forbidden,
        jsonBody[ApiSecurityError]
          .map(e => e: ApiIssue) {
            case e: ApiSecurityError => e
            case _                   => ApiSecurityError("Unknown security error")
          }
          .description("Insufficient permissions")
      ),
      // Fallback for any other ApiSecurityError to 401
      oneOfVariant(
        StatusCode.Unauthorized,
        jsonBody[ApiSecurityError].map(e => e: ApiIssue) {
          case e: ApiSecurityError => e
          case _                   => ApiSecurityError("Unknown security error")
        }
      )
    )

  val secureSystemEndpoint                           = systemEndpoint.securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  val secureAdminEndpoint                            = adminEndpoint.securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureStateEndpoint(plurial: Boolean = false)  = stateEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureMediaEndpoint(plurial: Boolean = false)  = mediaEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureStoreEndpoint(plurial: Boolean = false)  = storeEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureOwnerEndpoint(plurial: Boolean = false)  = ownerEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def securePersonEndpoint(plurial: Boolean = false) = personEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureBagEndpoint(plurial: Boolean = false)    = bagEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def secureFaceEndpoint(plurial: Boolean = false)   = faceEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)
  def securePortfolioEndpoint(plurial: Boolean = false) = portfolioEndpoint(plurial).securityIn(SecureEndpoints.bearerAuth).errorOut(securityError).zServerSecurityLogic(securityLogic)

  // Security logic that validates token when auth is enabled
  def securityLogic(token: String): ZIO[ApiEnv, ApiSecurityError, UserContext] =
    for {
      config  <- ApiConfig.config.orDie
      context <- SecureEndpoints.securityLogic(config.auth)(token)
    } yield context

  // -------------------------------------------------------------------------------------------------------------------
  def extractOwnerId(rawOwnerId: String) =
    ZIO
      .attempt(OwnerId.fromString(rawOwnerId))
      .mapError(err => ApiInvalidOrMissingInput("Invalid owner identifier"))

  def extractPersonId(rawPersonId: String) =
    ZIO
      .attempt(PersonId(ULID.fromString(rawPersonId)))
      .mapError(err => ApiInvalidOrMissingInput("Invalid person identifier"))

  def extractFaceId(rawFaceId: String) =
    ZIO
      .attempt(FaceId.fromString(rawFaceId))
      .mapError(err => ApiInvalidOrMissingInput("Invalid face identifier"))

  def extractMediaAccessKey(rawMediaAccessKey: String) =
    ZIO
      .attempt(MediaAccessKey.apply(rawMediaAccessKey))
      .mapError(err => ApiInvalidOrMissingInput("Invalid media access key"))

  def extractBagId(rawBagId: String) =
    ZIO
      .attempt(BagId(java.util.UUID.fromString(rawBagId)))
      .mapError(err => ApiInvalidOrMissingInput("Invalid bag identifier"))

  def extractPortfolioId(rawPortfolioId: String) =
    ZIO
      .attempt(PortfolioId(java.util.UUID.fromString(rawPortfolioId)))
      .mapError(err => ApiInvalidOrMissingInput("Invalid portfolio identifier"))

  def extractStoreId(rawStoreId: String) =
    ZIO
      .attempt(StoreId.fromString(rawStoreId))
      .mapError(err => ApiInvalidOrMissingInput("Invalid store identifier"))

  def extractOriginalId(rawOriginalId: UUID) =
    ZIO
      .attempt(OriginalId(rawOriginalId))
      .mapError(err => ApiInvalidOrMissingInput("Invalid original identifier"))

  // -------------------------------------------------------------------------------------------------------------------

  def stateGetLogic(originalId: OriginalId): ZIO[ApiEnv, ApiIssue, ApiState] = {
    for {
      state      <- MediaService
                      .stateGet(originalId)
                      .logError("Couldn't get state")
                      .mapError(err => ApiInternalError("Couldn't get state"))
                      .someOrFail(ApiResourceNotFound("Couldn't find state"))
      mediaTuple <- MediaService.mediaGet(originalId).orElseSucceed(None)
      taoState    = state
                      .into[ApiState]
                      .withFieldConst(_.mediaAccessKey, mediaTuple.map(_.key))
                      .transform
    } yield taoState
  }

  val stateGetEndpoint =
    secureStateEndpoint()
      .name("Get original state")
      .summary("Get original/media state information for the given original identifier")
      .description("Also get the related media access key for the selected original")
      .get
      .in(path[UUID]("originalId"))
      .out(jsonBody[ApiState])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawOriginalId =>
          extractOriginalId(rawOriginalId)
            .flatMap(originalId => stateGetLogic(originalId))
      )

  // -------------------------------------------------------------------------------------------------------------------

  def ownerCreateLogic(toCreate: ApiOwnerCreate): ZIO[ApiEnv, ApiInternalError, ApiOwner] = {
    for {
      owner   <- MediaService
                   .ownerCreate(None, toCreate.firstName, toCreate.lastName, toCreate.birthDate)
                   .mapError(err => ApiInternalError("Couldn't create owner"))
      taoOwner = owner.transformInto[ApiOwner]
      _       <- EventBusService.publish(ApiEvent("owner", Some(owner.id.toString), ApiEventAction.created))
    } yield taoOwner
  }

  val ownerCreateEndpoint =
    secureOwnerEndpoint()
      .name("Create an owner")
      .summary("Create a new media owner")
      .post
      .in(jsonBody[ApiOwnerCreate])
      .out(jsonBody[ApiOwner])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => toCreate => ownerCreateLogic(toCreate))

  def ownerGetLogic(ownerId: OwnerId): ZIO[ApiEnv, ApiIssue, ApiOwner] = {
    for {
      owner   <- MediaService
                   .ownerGet(ownerId)
                   .logError("Couldn't get owner")
                   .mapError(err => ApiInternalError("Couldn't get owner"))
                   .someOrFail(ApiResourceNotFound("Couldn't find owner"))
      taoOwner = owner.transformInto[ApiOwner]
    } yield taoOwner
  }

  val ownerGetEndpoint =
    secureOwnerEndpoint()
      .name("Get owner")
      .summary("Get all owner information for the given owner identifier")
      .get
      .in(path[String]("ownerId"))
      .out(jsonBody[ApiOwner])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawOwnerId =>
          extractOwnerId(rawOwnerId)
            .flatMap(ownerId => ownerGetLogic(ownerId))
      )

  def ownerUpdateLogic(ownerId: OwnerId, toUpdate: ApiOwnerUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    val logic = for {
      owner <- MediaService
                 .ownerGet(ownerId)
                 .logError("Couldn't get owner")
                 .mapError(err => ApiInternalError("Couldn't get owner"))
                 .someOrFail(ApiResourceNotFound("Couldn't find owner"))
      _     <- MediaService
                 .ownerUpdate(
                   ownerId,
                   firstName = toUpdate.firstName,
                   lastName = toUpdate.lastName,
                   birthDate = toUpdate.birthDate,
                   coverOriginalId = owner.originalId
                 )
                 .logError("Couldn't update owner")
                 .mapError(err => ApiInternalError("Couldn't update owner"))
      _     <- EventBusService.publish(ApiEvent("owner", Some(ownerId.toString), ApiEventAction.updated))
    } yield ()

    logic
  }

  val ownerUpdateEndpoint =
    secureOwnerEndpoint()
      .name("Update owner")
      .summary("Update owner configuration for the given owner identifier")
      .put
      .in(path[String]("ownerId"))
      .in(jsonBody[ApiOwnerUpdate]) // TODO security and regex fields
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawOwnerId, toUpdate) =>
          extractOwnerId(rawOwnerId)
            .flatMap(ownerId => ownerUpdateLogic(ownerId, toUpdate))
      )

  val ownerUpdateCoverEndpoint =
    secureOwnerEndpoint()
      .name("Update owner image cover")
      .summary("Update owner image cover for the given owner and original identifiers")
      .put
      .in(path[String]("ownerId"))
      .in("cover")
      .in(path[String]("mediaAccessKey"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawOwnerId, rawMediaAccessKey) =>
          for {
            ownerId        <- extractOwnerId(rawOwnerId)
            mediaAccessKey <- extractMediaAccessKey(rawMediaAccessKey)
            owner          <- ownerGetLogic(ownerId)
            media          <- mediaGetLogic(mediaAccessKey)
            _              <- MediaService
                                .ownerUpdate(
                                  ownerId = ownerId,
                                  firstName = owner.firstName,
                                  lastName = owner.lastName,
                                  birthDate = owner.birthDate,
                                  coverOriginalId = Some(media.original.id)
                                )
                                .logError("Couldn't update owner")
                                .mapError(err => ApiInternalError("Couldn't update owner"))
            _              <- EventBusService.publish(ApiEvent("owner", Some(ownerId.toString), ApiEventAction.updated))

          } yield ()
      )

  val ownerListLogic: ZStream[MediaService, Throwable, ApiOwner] = {
    MediaService
      .ownerList()
      .map(owner => owner.transformInto[ApiOwner])
      .mapError(err => ApiInternalError("Couldn't list owners"))
  }

  val ownerListEndpoint =
    secureOwnerEndpoint(true)
      .name("List owners")
      .summary("Stream all defined owners")
      .get
      .out(
        streamBody(ZioStreams)(ApiOwner.apiOwnerSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Owner JSON object per line)")
      ) // TODO how to provide information about the fact we want NDJSON output of ApiOwner ?
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = ownerListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  def storeCreateLogic(toCreate: ApiStoreCreate): ZIO[ApiEnv, ApiInternalError, ApiStore] = {
    for {
      store   <- MediaService
                   .storeCreate(
                     None,
                     name = toCreate.name,
                     ownerId = toCreate.ownerId,
                     baseDirectory = toCreate.baseDirectory,
                     includeMask = toCreate.includeMask,
                     ignoreMask = toCreate.ignoreMask
                   )
                   .mapError(err => ApiInternalError("Couldn't create store"))
      taoStore = store.transformInto[ApiStore]
      _       <- EventBusService.publish(ApiEvent("store", Some(store.id.toString), ApiEventAction.created))
    } yield taoStore
  }

  val storeCreateEndpoint =
    secureStoreEndpoint()
      .name("Create an store")
      .summary("Create a new media store")
      .post
      .in(jsonBody[ApiStoreCreate])
      .out(jsonBody[ApiStore])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => toCreate => storeCreateLogic(toCreate))

  def storeGetLogic(storeId: StoreId): ZIO[ApiEnv, ApiIssue, ApiStore] = {
    val logic = for {
      store   <- MediaService
                   .storeGet(storeId)
                   .logError("Couldn't get store")
                   .mapError(err => ApiInternalError("Couldn't get store"))
                   .someOrFail(ApiResourceNotFound("Couldn't find store"))
      taoStore = store.transformInto[ApiStore]
    } yield taoStore

    logic
  }

  val storeGetEndpoint =
    secureStoreEndpoint()
      .name("Get store")
      .summary("Get all store information for the given store identifier")
      .get
      .in(path[String]("storeId"))
      .out(jsonBody[ApiStore])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawStoreId =>
          extractStoreId(rawStoreId)
            .flatMap(storeId => storeGetLogic(storeId))
      )

  def storeUpdateLogic(storeId: StoreId, toUpdate: ApiStoreUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    val logic = for {
      store <- MediaService
                 .storeGet(storeId)
                 .logError("Couldn't get store")
                 .mapError(err => ApiInternalError("Couldn't get store"))
                 .someOrFail(ApiResourceNotFound("Couldn't find store"))
      _     <- MediaService
                 .storeUpdate(storeId, name = toUpdate.name, baseDirectory = toUpdate.baseDirectory, includeMask = toUpdate.includeMask, ignoreMask = toUpdate.ignoreMask)
                 .logError("Couldn't update store")
                 .mapError(err => ApiInternalError("Couldn't update store"))
      _     <- EventBusService.publish(ApiEvent("store", Some(storeId.toString), ApiEventAction.updated))
    } yield ()

    logic
  }

  val storeUpdateEndpoint =
    secureStoreEndpoint()
      .name("Update store")
      .summary("Update store configuration for the given store identifier")
      .put
      .in(path[String]("storeId"))
      .in(jsonBody[ApiStoreUpdate]) // TODO security and regex fields
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawStoreId, toUpdate) =>
          extractStoreId(rawStoreId)
            .flatMap(storeId => storeUpdateLogic(storeId, toUpdate))
      )

  val storeListLogic: ZStream[MediaService, Throwable, ApiStore] = {
    MediaService
      .storeList()
      .map(store => store.transformInto[ApiStore])
      .mapError(err => ApiInternalError("Couldn't list stores"))
  }

  val storeListEndpoint =
    secureStoreEndpoint(true)
      .name("List stores")
      .summary("Stream all defined stores")
      .get
      .out(
        streamBody(ZioStreams)(ApiStore.apiStoreSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Store JSON object per line)")
          // .schema(summon[Schema[List[ApiStore]]])
      ) // TODO how to provide information about the fact we want NDJSON output of ApiStore ?
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = storeListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )
  // -------------------------------------------------------------------------------------------------------------------

  /** Single place the `Media` -> `ApiMedia` mapping lives. `autoDescription` (the model-generated
    * caption) is not on `Media`, so callers pass it explicitly: the single-media endpoints fetch
    * it (`MediaService.mediaCaptionGet`, a pure read), the bulk streams pass `None` to avoid an
    * extra point read per item.
    */
  def toApiMedia(mediaTuple: MediaTuple, autoDescription: Option[MediaDescription]): ApiMedia =
    mediaTuple.media.into[ApiMedia]
      .withFieldConst(_.accessKey, mediaTuple.key)
      .withFieldConst(_.autoDescription, autoDescription)
      .withFieldComputed(_.location, media => media.location.map(_.transformInto[ApiLocation]))
      .withFieldComputed(_.place, media => media.place.map(_.transformInto[ApiPlace]))
      .withFieldComputed(_.bag, media => media.bag.map(_.transformInto[ApiBag]))
      .transform

  def mediaGetLogic(accessKey: MediaAccessKey): ZIO[ApiEnv, ApiIssue, ApiMedia] = {
    val logic = for {
      tuple   <- MediaService
                   .mediaGet(accessKey)
                   .logError("Couldn't get media")
                   .mapError(err => ApiInternalError("Couldn't get media"))
                   .someOrFail(ApiResourceNotFound("Couldn't find media"))
      caption <- MediaService
                   .mediaCaptionGet(tuple.media.original.id)
                   .mapError(err => ApiInternalError("Couldn't get media caption"))
      taoMedia = toApiMedia(tuple, caption.map(MediaDescription.apply))
    } yield taoMedia

    logic
  }

  val mediaGetEndpoint =
    secureMediaEndpoint()
      .name("Get media")
      .summary("Get all media information for the given media access key")
      .get
      .in(path[String]("mediaAccessKey"))
      .out(jsonBody[ApiMedia])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawMediaAccessKey =>
          extractMediaAccessKey(rawMediaAccessKey)
            .flatMap(mediaAccessKey => mediaGetLogic(mediaAccessKey))
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Visually similar photos: brute-force cosine over the stored whole-image feature
  // vectors, best match first, the reference photo itself excluded.
  val mediaSimilarDefaultCount = 30
  val mediaSimilarMaxCount     = 100

  def mediaSimilarLogic(accessKey: MediaAccessKey, count: Option[Int]): ZStream[MediaService, Throwable, ApiMedia] = {
    val effectiveCount = count.getOrElse(mediaSimilarDefaultCount).max(0).min(mediaSimilarMaxCount)
    val rankedEffect   = for {
      mayBeTuple <- MediaService.mediaGet(accessKey)
      ranked     <- ZIO.foreach(mayBeTuple)(tuple => MediaService.mediaSimilar(tuple.media.original.id, effectiveCount))
    } yield ranked.getOrElse(Nil)

    ZStream
      .fromIterableZIO(rankedEffect)
      .mapZIO((originalId, _) => MediaService.mediaGet(originalId))
      .collectSome
      .map(mediaTuple => toApiMedia(mediaTuple, None))
      .mapError(err => ApiInternalError("Couldn't stream similar medias"))
  }

  val mediaSimilarEndpoint =
    secureMediaEndpoint()
      .name("List similar medias")
      .summary("Stream the medias most visually similar to the given one, best match first")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("similar")
      .in(query[Option[Int]]("count").description(s"maximum number of similar medias to return (default $mediaSimilarDefaultCount, max $mediaSimilarMaxCount)"))
      .out(
        streamBody(ZioStreams)(ApiMedia.apiMediaSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Media JSON object per line, ranked most similar first)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawMediaAccessKey, count) =>
          for {
            accessKey <- extractMediaAccessKey(rawMediaAccessKey)
            ms        <- ZIO.service[MediaService]
            byteStream = mediaSimilarLogic(accessKey, count)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Free-text search over the OpenSearch/Elasticsearch index (kept in sync by the live publish path
  // and rebuilt wholesale by the `SearchReindex` CLI). Matches across description, keywords, bag,
  // AI classifications & detected objects, identified people, camera and reverse-geocoded place;
  // results come back ranked by relevance, then most recent first. Yields nothing (not an error)
  // when search is disabled or the query is blank.
  val mediaSearchDefaultCount = 60
  val mediaSearchMaxCount     = 1000

  def mediaSearchLogic(queryString: String, count: Option[Int]): ZStream[MediaService & SearchService, Throwable, ApiMedia] = {
    val effectiveCount    = count.getOrElse(mediaSearchDefaultCount).max(0).min(mediaSearchMaxCount)
    val originalIdsEffect  = SearchService
      .search(queryString, effectiveCount)
      .mapError(issue => new RuntimeException(issue.message): Throwable)
      .map(_.flatMap(idString => scala.util.Try(OriginalId(UUID.fromString(idString))).toOption))
    ZStream
      .fromIterableZIO(originalIdsEffect)
      .mapZIO(originalId => MediaService.mediaGet(originalId))
      .collectSome
      .map(mediaTuple => toApiMedia(mediaTuple, None))
      .mapError(err => ApiInternalError("Couldn't stream search results"))
  }

  val mediaSearchEndpoint =
    secureMediaEndpoint(true)
      .name("Search medias")
      .summary("Free-text search over the indexed medias, best match first then most recent")
      .in("search")
      .in(query[String]("query").description("free-text query string"))
      .in(query[Option[Int]]("count").description(s"maximum number of results (default $mediaSearchDefaultCount, max $mediaSearchMaxCount)"))
      .get
      .out(
        streamBody(ZioStreams)(ApiMedia.apiMediaSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Media JSON object per line, ranked most relevant first)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        (queryString, count) =>
          for {
            ms        <- ZIO.service[MediaService]
            ss        <- ZIO.service[SearchService]
            byteStream = mediaSearchLogic(queryString, count)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms) ++ ZEnvironment(ss))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Visual-similarity clusters, computed offline by the `MediaFeaturesClustering` CLI.

  def mediaClustersListLogic: ZStream[MediaService, Throwable, ApiMediaCluster] = {
    ZStream
      .fromIterableZIO(MediaService.mediaClusterList())
      .mapZIO { (clusterId, size) =>
        MediaService
          .mediaClusterMembers(clusterId)
          .runHead
          .map(cover => ApiMediaCluster(clusterId = clusterId, size = size, coverAccessKey = cover.map(_.key)))
      }
      .mapError(err => ApiInternalError("Couldn't list media clusters"))
  }

  val mediaClustersListEndpoint =
    secureMediaEndpoint(true)
      .name("List media clusters")
      .summary("Stream every cluster of visually similar photos, largest first")
      .in("clusters")
      .get
      .out(
        streamBody(ZioStreams)(ApiMediaCluster.apiMediaClusterSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one MediaCluster JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = mediaClustersListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  def mediaClusterMembersLogic(clusterId: Int): ZStream[MediaService, Throwable, ApiMedia] = {
    MediaService
      .mediaClusterMembers(clusterId)
      .map(mediaTuple => toApiMedia(mediaTuple, None))
      .mapError(err => ApiInternalError("Couldn't stream cluster medias"))
  }

  val mediaClusterGetEndpoint =
    secureMediaEndpoint(true)
      .name("List medias in a cluster")
      .summary("Stream the medias belonging to one visual-similarity cluster")
      .in("clusters")
      .in(path[Int]("clusterId"))
      .get
      .out(
        streamBody(ZioStreams)(ApiMedia.apiMediaSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Media JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        clusterId =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = mediaClusterMembersLogic(clusterId)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------
  def mediaUpdateLogic(accessKey: MediaAccessKey, toUpdate: ApiMediaUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    val logic = for {
      mediaTuple      <- MediaService
                           .mediaGet(accessKey)
                           .logError("Couldn't get media")
                           .mapError(err => ApiInternalError("Couldn't get media"))
                           .someOrFail(ApiResourceNotFound("Couldn't find media"))
      original         = mediaTuple.media.original
      previousRotation = mediaTuple.media.orientation.orElse(original.orientation).map(_.rotationDegrees).getOrElse(0)
      newRotation      = toUpdate.orientation.orElse(original.orientation).map(_.rotationDegrees).getOrElse(0)
      newLocation      = toUpdate.userDefinedLocation.transformInto[Option[Location]]
      _               <- MediaService
                           .mediaUpdate(
                             accessKey,
                             mediaTuple.media.copy(
                               description = toUpdate.description,
                               starred = toUpdate.starred,
                               keywords = toUpdate.keywords,
                               orientation = toUpdate.orientation,
                               shootDateTime = toUpdate.shootDateTime,
                               userDefinedLocation = newLocation,
                               userDefinedPlace = toUpdate.userDefinedPlace.transformInto[Option[Place]]
                             )
                           )
                           .logError("Couldn't update media")
                           .mapError(err => ApiInternalError("Couldn't update media"))
      // Neighbours without GPS may have deduced their location from this media's previous one (a
      // corrected wrong GPS fix typically) - and its own deducted place is now stale too.
      _               <- MediaService
                           .locationInductionRefreshAround(original.id)
                           .logError("Couldn't refresh the deduced locations around the media")
                           .mapError(err => ApiInternalError("Couldn't refresh the deduced locations around the media"))
                           .when(newLocation != mediaTuple.media.userDefinedLocation)
      // The orientation just changed : existing face boxes/thumbnails were computed against the
      // previous rotation and are now misaligned - remap them (in place, no data loss) rather than
      // leaving stale faces behind.
      _               <- MediaService
                           .facesRemapForRotation(original.id, previousRotation, newRotation)
                           .logError("Couldn't remap faces for the new orientation")
                           .mapError(err => ApiInternalError("Couldn't remap faces for the new orientation"))
                           .when(previousRotation != newRotation)
      // The whole-image embedding describes the photo as it is meant to be seen, and the model is
      // not rotation invariant - so it is as stale as the face crops were, and is redone here.
      // Visual-similarity clusters are built offline and are not refreshed by this.
      _               <- MediaService
                           .mediaFeaturesRecompute(original.id)
                           .logError("Couldn't recompute media features for the new orientation")
                           .mapError(err => ApiInternalError("Couldn't recompute media features for the new orientation"))
                           .when(previousRotation != newRotation)
      _               <- EventBusService.publish(ApiEvent("media", Some(accessKey.toString), ApiEventAction.updated))
      // One event per remapped face, and their *face* ids : the id of a "face" event is what
      // listeners re-read the face by, so an originalId here would send them looking for a face
      // that does not exist - and silently drop the update instead of refreshing anything.
      remappedFaceIds <- MediaService
                           .originalFaces(original.id)
                           .map(_.map(_.faces.map(_.faceId)).getOrElse(Nil))
                           .logError("Couldn't list the remapped faces")
                           .mapError(err => ApiInternalError("Couldn't list the remapped faces"))
                           .when(previousRotation != newRotation)
                           .map(_.getOrElse(Nil))
      _               <- ZIO.foreachDiscard(remappedFaceIds)(faceId => EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.updated)))
    } yield ()

    logic
  }

  val mediaUpdateEndpoint =
    secureMediaEndpoint()
      .name("Update media")
      .summary("Update media information for the given media identifier")
      .put
      .in(path[String]("mediaAccessKey"))
      .in(jsonBody[ApiMediaUpdate])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawMediaAccessKey, toUpdate) =>
          extractMediaAccessKey(rawMediaAccessKey)
            .flatMap(mediaAccessKey => mediaUpdateLogic(mediaAccessKey, toUpdate))
      )

  // -------------------------------------------------------------------------------------------------------------------
  def mediaUpdateStarredLogic(accessKey: MediaAccessKey, state: Boolean): ZIO[ApiEnv, ApiIssue, Unit] = {
    for {
      mediaTuple <- MediaService
                      .mediaGet(accessKey)
                      .logError("Couldn't get media")
                      .mapError(err => ApiInternalError("Couldn't get media"))
                      .someOrFail(ApiResourceNotFound("Couldn't find media"))
      _          <- MediaService
                      .mediaUpdate(accessKey, mediaTuple.media.copy(starred = Starred(state)))
                      .logError("Couldn't update media")
                      .mapError(err => ApiInternalError("Couldn't update media"))
      _          <- EventBusService.publish(ApiEvent("media", Some(accessKey.toString), ApiEventAction.updated))
    } yield ()
  }

  val mediaUpdateStarredEndpoint =
    secureMediaEndpoint()
      .name("Update media starred state")
      .summary("Update media starred state for the given media identifier")
      .put
      .in(path[String]("mediaAccessKey"))
      .in("starred")
      .in(query[Boolean]("state"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawMediaAccessKey, state) =>
          extractMediaAccessKey(rawMediaAccessKey)
            .flatMap(mediaAccessKey => mediaUpdateStarredLogic(mediaAccessKey, state))
      )
  // -------------------------------------------------------------------------------------------------------------------

  /** Asks the captioner for a new auto description of the media (replacing the stored one), then
    * publishes the media again to the search engine. Waits for the model's answer.
    */
  def mediaAutoDescriptionRecomputeLogic(accessKey: MediaAccessKey): ZIO[ApiEnv, ApiIssue, ApiMedia] =
    for {
      mediaTuple <- MediaService
                      .mediaGet(accessKey)
                      .logError("Couldn't get media")
                      .mapError(err => ApiInternalError("Couldn't get media"))
                      .someOrFail(ApiResourceNotFound("Couldn't find media"))
      originalId  = mediaTuple.media.original.id
      _          <- MediaService
                      .originalCaptionRecompute(originalId)
                      .logError("Couldn't recompute the auto description")
                      .mapError(err => ApiInternalError(s"Couldn't recompute the auto description : ${err.getMessage}"))
      _          <- MediaService
                      .searchPublish(originalId)
                      .logError("Couldn't publish the new auto description to the search engine")
                      .ignore // the search engine follows at the next reindex
      _          <- EventBusService.publish(ApiEvent("media", Some(accessKey.toString), ApiEventAction.updated))
      media      <- mediaGetLogic(accessKey)
    } yield media

  val mediaAutoDescriptionRecomputeEndpoint =
    secureMediaEndpoint()
      .name("Recompute media auto description")
      .summary("Ask the image-to-text model for a new auto description of the given media")
      .post
      .in(path[String]("mediaAccessKey"))
      .in("auto-description")
      .out(jsonBody[ApiMedia])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawMediaAccessKey =>
          extractMediaAccessKey(rawMediaAccessKey)
            .flatMap(mediaAccessKey => mediaAutoDescriptionRecomputeLogic(mediaAccessKey))
      )
  // -------------------------------------------------------------------------------------------------------------------

  enum WhichMedia {
    case Original
    case Normalized
    case Miniature
  }

  def mediaGetImageBytesStream(accessKey: MediaAccessKey, whichMedia: WhichMedia): ZIO[ApiEnv, ApiIssue, (Media, ZStream[MediaService, ApiInternalError, Byte])] = {
    val logic = for {
      mediaTuple      <- MediaService
                           .mediaGet(accessKey)
                           .logError("Couldn't get media")
                           .mapError(err => ApiInternalError("Couldn't get media"))
                           .someOrFail(ApiResourceNotFound("Couldn't find media"))
      imageBytesStream = whichMedia match {
                           case WhichMedia.Original   => MediaService.mediaOriginalRead(mediaTuple.key)
                           case WhichMedia.Normalized => MediaService.mediaNormalizedRead(mediaTuple.key)
                           case WhichMedia.Miniature  => MediaService.mediaMiniatureRead(mediaTuple.key)
                         }
    } yield (mediaTuple.media, imageBytesStream.mapError(err => ApiInternalError("Couldn't read media")))

    logic
  }

  def mediaGetImageBytesLogic(rawMediaAccessKey: String, whichMedia: WhichMedia) = {
    for {
      mediaKey            <- extractMediaAccessKey(rawMediaAccessKey)
      (media, byteStream) <- mediaGetImageBytesStream(mediaKey, whichMedia)
      ms                  <- ZIO.service[MediaService]
      httpStream           = byteStream.provideEnvironment(ZEnvironment(ms))
    } yield (MediaType.ImageJpeg.toString, httpStream)
  }

  // -------------------------------------------------------------------------------------------------------------------

  // We need to read the config to set the cache header, but endpoints are defined as vals.
  // We can wrap the header logic or rely on the fact that ApiConfig.config is a ZIO effect.
  // Ideally, we'd restructure to build endpoints after config, but for minimal intrusion:
  // We'll define a placeholder or read it unsafely/default if necessary?
  // No, let's use a serverLogic wrapper or just a fixed value if dynamic is too hard in this structure.
  // Actually, 'header' in tapir output is static unless mapped.
  // Let's use a Task/ZIO to build the header output? Tapir doesn't support ZIO in definition easily.
  // Best approach: Use a var or lazy val initialized early, OR just assume a default since we can't change the val structure easily without refactoring 'ApiApp' into a class/layer.

  // WAIT: ApiApp is an object extending ZIOAppDefault. config is available via ApiConfig.config effect.
  // But 'mediaContentGetOriginalEndpoint' is a val. It is evaluated at initialization time.
  // We cannot use the effectful config here.
  // HOWEVER: We can use `out(header[String]("Cache-Control"))` and provide the value in the serverLogic.

  // Let's modify the endpoints to include the header in the output definition, and then provide the value in the logic.

  // Helper to add cache control
  def addCacheHeader[R, E, Err](logic: ZIO[R, E, (String, ZStream[Any, Err, Byte])]): ZIO[R, E, (String, String, ZStream[Any, Err, Byte])] = {
    for {
      config               <- ApiConfig.config.orDie
      tuple                <- logic
      (contentType, stream) = tuple
      cacheControl          = s"private, max-age=${config.cacheMaxAgeSeconds}"
    } yield (contentType, cacheControl, stream)
  }

  // Media originals, normalized renditions and miniatures are immutable : their bytes are derived
  // once from a file that never changes, so they can be cached for as long as the config says.
  // A *face* crop is not - it is re-cut whenever the media is rotated or repaired, at a URL that
  // stays the same. Cached for the config duration it would keep showing the old crop long after
  // the fix, which is exactly the trap of "I rotated it and nothing changed". Kept short enough
  // that a repair shows up on its own, long enough that scrolling a grid of hundreds of face tiles
  // still hits the cache.
  val faceContentMaxAgeSeconds = 60

  def addFaceCacheHeader[R, E, Err](logic: ZIO[R, E, (String, ZStream[Any, Err, Byte])]): ZIO[R, E, (String, String, ZStream[Any, Err, Byte])] = {
    for {
      config               <- ApiConfig.config.orDie
      tuple                <- logic
      (contentType, stream) = tuple
      maxAge                = math.min(config.cacheMaxAgeSeconds, faceContentMaxAgeSeconds)
      cacheControl          = s"private, max-age=$maxAge"
    } yield (contentType, cacheControl, stream)
  }

  // -------------------------------------------------------------------------------------------------------------------
  val mediaContentGetOriginalEndpoint =
    secureMediaEndpoint()
      .name("Get media original size image")
      .summary("Get media original size image content")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("content" / "original")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(streamBinaryBody(ZioStreams)(CodecFormat.OctetStream()))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user => rawMediaAccessKey => addCacheHeader(mediaGetImageBytesLogic(rawMediaAccessKey, WhichMedia.Original)))

  // -------------------------------------------------------------------------------------------------------------------

  val mediaContentGetNormalizedEndpoint =
    secureMediaEndpoint()
      .name("Get media normalized image")
      .summary("Get media normalized image content")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("content" / "normalized")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(streamBinaryBody(ZioStreams)(CodecFormat.OctetStream()))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user => rawMediaAccessKey => addCacheHeader(mediaGetImageBytesLogic(rawMediaAccessKey, WhichMedia.Normalized)))

  // -------------------------------------------------------------------------------------------------------------------

  val mediaContentGetMiniatureEndpoint =
    secureMediaEndpoint()
      .name("Get media miniature image")
      .summary("Get media miniature image content")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("content" / "miniature")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(streamBinaryBody(ZioStreams)(CodecFormat.OctetStream()))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user => rawMediaAccessKey => addCacheHeader(mediaGetImageBytesLogic(rawMediaAccessKey, WhichMedia.Miniature)))

  // -------------------------------------------------------------------------------------------------------------------
  // Between the miniature (256 pixels, blurred on a phone's dense screen) and the normalized rendition (1920 pixels,
  // far too heavy for a grid) : rendered at its first request then kept on disk (MediaTiles).

  val mediaContentGetTileEndpoint =
    secureMediaEndpoint()
      .name("Get media tile image")
      .summary("Get media image content sized for the tiles of a grid on a high density screen")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("content" / "tile")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(byteArrayBody)
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawMediaAccessKey =>
          for {
            mediaKey <- extractMediaAccessKey(rawMediaAccessKey)
            config   <- ApiConfig.config.orDie
            bytes    <- MediaTiles
                          .tile(mediaKey)
                          .logError("Couldn't render media tile")
                          .mapError(_ => ApiInternalError("Couldn't render media tile"))
                          .someOrFail(ApiResourceNotFound("No image for this media yet"))
          } yield (MediaType.ImageJpeg.toString, s"private, max-age=${config.cacheMaxAgeSeconds}", bytes)
      )

  // -------------------------------------------------------------------------------------------------------------------

  def mediaListLogic(filterHasLocation: Option[Boolean]): ZStream[MediaService, Throwable, ApiMedia] = {
    MediaService
      .mediaList()
      .filter(mediaTuple => filterHasLocation.isEmpty || mediaTuple.media.location.isDefined == filterHasLocation.get)
      .map(mediaTuple => toApiMedia(mediaTuple, None))
      .mapError(err => ApiInternalError("Couldn't list medias"))
  }

  val mediaListEndpoint =
    secureMediaEndpoint(true)
      .name("List medias")
      .summary("Stream all defined medias")
      .in(query[Option[Boolean]]("filterHasLocation"))
      .get
      .out(
        streamBody(ZioStreams)(ApiMedia.apiMediaSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Store JSON object per line)")
          // .schema(summon[Schema[List[ApiMedia]]])
      ) // TODO how to provide information about the fact we want NDJSON output of ApiMedia ?
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        (filterHasLocation) =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = mediaListLogic(filterHasLocation)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Slim NDJSON projection used by the map tab. Walks the GEO index so only
  // located medias are read, and skips the Original+Bags join entirely.
  def mediaLocationListLogic: ZStream[MediaService, Throwable, ApiMediaLocation] = {
    MediaService
      .mediaLocationList()
      .map { mediaLocation =>
        ApiMediaLocation(
          accessKey = mediaLocation.accessKey,
          latitude = mediaLocation.latitude,
          longitude = mediaLocation.longitude,
          shootDateTime = mediaLocation.shootDateTime,
          starred = mediaLocation.starred,
          bagId = mediaLocation.bagId,
          displayRotation = mediaLocation.displayRotation
        )
      }
      .mapError(err => ApiInternalError("Couldn't list media locations"))
  }

  val mediaLocationListEndpoint =
    secureMediaEndpoint(true)
      .name("List media locations")
      .summary("Stream the slim location-only projection of every located media (for the map tab)")
      .in("locations")
      .get
      .out(
        streamBody(ZioStreams)(ApiMediaLocation.apiMediaLocationSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one MediaLocation JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = mediaLocationListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Stream up to `limit` medias starting just after `fromKey`, walking the
  // timestamp index in either direction. Lets the mosaic UI fetch a whole
  // page of tiles in one HTTP call instead of one round trip per neighbour.
  // Hard caps the limit so a misbehaving client can't ask for the world.
  val mediaStreamMaxLimit = 200

  def mediaStreamLogic(fromKey: String, backward: Boolean, limit: Option[Int], inclusive: Boolean): ZStream[MediaService, Throwable, ApiMedia] = {
    val effectiveLimit = limit.getOrElse(50).max(0).min(mediaStreamMaxLimit)
    val key            = MediaAccessKey(fromKey)
    MediaService
      .mediaStream(key, backward, effectiveLimit, inclusive)
      .map(mediaTuple => toApiMedia(mediaTuple, None))
      .mapError(err => ApiInternalError("Couldn't stream medias"))
  }

  val mediaStreamEndpoint =
    secureMediaEndpoint(true)
      .name("Stream medias from a key")
      .summary("Stream up to `limit` medias starting just after `fromKey`, forward (newer, default) or backward (older)")
      .in("stream")
      .in(query[String]("fromKey").description("media access key to start streaming from (exclusive)"))
      .in(query[Option[Boolean]]("backward").description("if true, walk toward older medias instead of newer"))
      .in(query[Option[Int]]("limit").description(s"maximum number of medias to return (default 50, max $mediaStreamMaxLimit)"))
      .in(query[Option[Boolean]]("inclusive").description("if true, `fromKey`'s own media is emitted first (so the key marks the exact start of a page)"))
      .get
      .out(
        streamBody(ZioStreams)(ApiMedia.apiMediaSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Media JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        (fromKey, backward, limit, inclusive) =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = mediaStreamLogic(fromKey, backward.getOrElse(false), limit, inclusive.getOrElse(false))
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  // The mosaic renders a virtualized grid: to size its scrollbar it needs the exact number of
  // medias up front, and to render an arbitrary scroll offset it needs to turn that offset into a
  // key it can stream from. Both come from a single index-only walk here (no media records are
  // read), returning the total plus one anchor key every `step` medias, newest-first.
  val mediaTimelineDefaultStep = 100
  val mediaTimelineMinStep     = 20

  def mediaTimelineLogic(step: Option[Int], zone: Option[String]): ZIO[MediaService, ApiIssue, ApiMediaTimeline] = {
    val effectiveStep = step.getOrElse(mediaTimelineDefaultStep).max(mediaTimelineMinStep).min(mediaStreamMaxLimit)
    for {
      daysZone <- ZIO
                    .foreach(zone)(name => ZIO.attempt(java.time.ZoneId.of(name)))
                    .mapError(_ => ApiInvalidOrMissingInput("Unknown time zone, expected a name such as Europe/Paris"))
      timeline <- MediaService
                    .mediaTimeline(effectiveStep, daysZone)
                    .mapError(_ => ApiInternalError("Couldn't build the media timeline"))
    } yield ApiMediaTimeline(
      total = timeline.total,
      step = timeline.step,
      anchors = timeline.anchors.map(anchor => ApiMediaTimelineAnchor(offset = anchor.offset, accessKey = anchor.accessKey, timestamp = anchor.timestamp)),
      days = timeline.days.map(day => ApiMediaTimelineDay(date = day.date, count = day.count))
    )
  }

  val mediaTimelineEndpoint =
    secureMediaEndpoint(true)
      .name("Media timeline")
      .summary("Total media count plus a newest-first seek table with one anchor key every `step` medias, and the medias of each day when a time zone is given")
      .in("timeline")
      .in(query[Option[Int]]("step").description(s"medias between two anchors (default $mediaTimelineDefaultStep, clamped to [$mediaTimelineMinStep, $mediaStreamMaxLimit])"))
      .in(query[Option[String]]("zone").description("time zone (Europe/Paris...) of the days to count the medias of, no days without it"))
      .get
      .out(jsonBody[ApiMediaTimeline])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user => (step, zone) => mediaTimelineLogic(step, zone))

  // -------------------------------------------------------------------------------------------------------------------
  enum MediaSelector {
    case random
    case first
    case previous
    case next
    case last
  }

  object MediaSelector {
    given PlainCodec[MediaSelector] = Codec.derivedEnumeration[String, MediaSelector].defaultStringBased
  }

  val mediaSelectRandomLogic = for {
    maxPosition <- MediaService
                     .mediaMaxPosition()
                     .mapError(err => ApiInternalError("Couldn't get medias max position"))
                     .someOrFail(ApiResourceNotFound("No media available"))
    index       <- Random.nextLongBounded(maxPosition + 1L)
    media       <- MediaService
                     .mediaGetAt(index)
                     .some
                     .mapError(err => ApiInternalError("Couldn't get a random media"))
  } yield media

  val mediaSelectFirstLogic = {
    MediaService
      .mediaFirst()
      .some
      .mapError(err => ApiResourceNotFound("Couldn't find first media"))
  }

  val mediaSelectLastLogic = {
    MediaService
      .mediaLast()
      .some
      .mapError(err => ApiResourceNotFound("Couldn't find last media"))
  }

  def mediaSelectPreviousLogic(nearKey: MediaAccessKey) = {
    MediaService
      .mediaPrevious(nearKey)
      .some
      .mapError(err => ApiResourceNotFound("Couldn't find previous media"))
  }

  def mediaSelectNextLogic(nearKey: MediaAccessKey) = {
    MediaService
      .mediaNext(nearKey)
      .some
      .mapError(err => ApiResourceNotFound("Couldn't find next media"))
  }

  val mediaSelectEndpoint =
    secureMediaEndpoint()
      .name("Get media information")
      .summary("Get information from a random, first, last, previous of, or next to media")
      .get
      .in(query[MediaSelector]("select"))
      .in(query[Option[String]]("referenceMediaAccessKey").description("previous or next media from the provided a reference media"))
      .in(query[Option[OffsetDateTime]]("referenceMediaTimestamp").description("previous or next media from the provided timestamp"))
      .out(jsonBody[ApiMedia])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .serverLogic[ApiEnv](user =>
        (selectCriteria, mayBeRawKey, mayBeMediaTimestamp) =>
          for {
            nearKey    <- ZIO
                            .attempt(
                              mayBeRawKey
                                .map(rawKey => MediaAccessKey(rawKey))
                                .orElse(mayBeMediaTimestamp.map(timestamp => MediaAccessKey(timestamp)))
                            )
                            .mapError(err => ApiInvalidOrMissingInput("Invalid media access key"))
            mediaTuple <- selectCriteria match {
                            case MediaSelector.random                        => mediaSelectRandomLogic
                            case MediaSelector.first                         => mediaSelectFirstLogic
                            case MediaSelector.previous if nearKey.isDefined => mediaSelectPreviousLogic(nearKey.get)
                            case MediaSelector.previous                      => ZIO.fail(ApiInvalidOrMissingInput("Missing required referenceMediaAccessKey parameter"))
                            case MediaSelector.next if nearKey.isDefined     => mediaSelectNextLogic(nearKey.get)
                            case MediaSelector.next                          => ZIO.fail(ApiInvalidOrMissingInput("Missing required referenceMediaAccessKey parameter"))
                            case MediaSelector.last                          => mediaSelectLastLogic
                          }
            caption    <- MediaService
                            .mediaCaptionGet(mediaTuple.media.original.id)
                            .mapError(err => ApiInternalError("Couldn't get media caption"))
            taoMedia    = toApiMedia(mediaTuple, caption.map(MediaDescription.apply))
          } yield taoMedia
      )

  // -------------------------------------------------------------------------------------------------------------------

  def mediaFacesGetLogic(accessKey: MediaAccessKey): ZIO[ApiEnv, ApiIssue, ApiOriginalFaces] = {
    val logic = for {
      media           <- mediaGetLogic(accessKey)
      originalFaces   <- MediaService
                           .originalFaces(media.original.id)
                           .logError("Couldn't get media faces")
                           .mapError(err => ApiInternalError("Couldn't get media faces"))
                           .someOrFail(ApiResourceNotFound("Couldn't find media faces"))
      taoOriginalFaces = originalFaces.transformInto[ApiOriginalFaces](using ApiOriginalFaces.apiOriginalFacesTransformer)
    } yield taoOriginalFaces

    logic
  }

  val mediaFacesGetEndpoint =
    secureMediaEndpoint()
      .name("Get media faces")
      .summary("Get media identified people faces for the given media access key")
      .get
      .in(path[String]("mediaAccessKey"))
      .in("faces")
      .out(jsonBody[ApiOriginalFaces])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawMediaAccessKey =>
          extractMediaAccessKey(rawMediaAccessKey)
            .flatMap(mediaAccessKey => mediaFacesGetLogic(mediaAccessKey))
      )

  // -------------------------------------------------------------------------------------------------------------------

  def faceListLogic(inferred: Boolean): ZStream[MediaService, Throwable, ApiDetectedFace] = {
    MediaService
      .faceList()
      .filter(face => !inferred || (face.identifiedPersonId.isEmpty && face.inferredIdentifiedPersonId.isDefined))
      .map(face => face.transformInto[ApiDetectedFace])
      .mapError(err => ApiInternalError("Couldn't list detected faces"))
  }

  val faceListEndpoint =
    secureFaceEndpoint(true)
      .name("List faces")
      .summary("Stream people faces")
      .in(query[Option[Boolean]]("inferred").description("if true, only the faces whose person was inferred and still has to be confirmed"))
      .get
      .out(
        streamBody(ZioStreams)(ApiDetectedFace.apiDetectedFaceSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Store JSON object per line)")
          // .schema(summon[Schema[List[ApiDetectedFace]]])
      ) // TODO how to provide information about the fact we want NDJSON output of ApiDetectedFace ?
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        inferred =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = faceListLogic(inferred.getOrElse(false))
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  def faceCreateLogic(toCreate: ApiFaceCreate): ZIO[ApiEnv, ApiInternalError, ApiFace] = {
    for {
      face   <- MediaService
                  .faceCreate(None, toCreate.originalId, toCreate.box.transformInto[BoundingBox])
                  .mapError(err => ApiInternalError("Couldn't create face"))
      apiFace = face.transformInto[ApiFace]
      _      <- EventBusService.publish(ApiEvent("face", Some(face.faceId.toString), ApiEventAction.created))
    } yield apiFace
  }

  val faceCreateEndpoint =
    secureFaceEndpoint()
      .name("Create a face")
      .summary("Create a new face within the given original")
      .post
      .in(jsonBody[ApiFaceCreate])
      .out(jsonBody[ApiFace])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => toCreate => faceCreateLogic(toCreate))

  def faceGetLogic(faceId: FaceId): ZIO[ApiEnv, ApiIssue, ApiDetectedFace] = {
    val logic = for {
      face   <- MediaService
                  .faceGet(faceId)
                  .logError("Couldn't get face")
                  .mapError(err => ApiInternalError("Couldn't get face"))
                  .someOrFail(ApiResourceNotFound("Couldn't find face"))
      taoFace = face.transformInto[ApiDetectedFace]
    } yield taoFace

    logic
  }

  val faceGetEndpoint =
    secureFaceEndpoint()
      .name("Get face")
      .summary("Get all face information for the given face identifier")
      .get
      .in(path[String]("faceId"))
      .out(jsonBody[ApiDetectedFace])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawFaceId =>
          extractFaceId(rawFaceId)
            .flatMap(id => faceGetLogic(id))
      )

  val faceDeleteEndpoint =
    secureFaceEndpoint()
      .name("Delete face")
      .summary("Delete face for the given face identifier")
      .delete
      .in(path[String]("faceId"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv] { user => rawFaceId =>
        for {
          faceId <- extractFaceId(rawFaceId)
          _      <- MediaService
                      .faceDelete(faceId)
                      .mapError(err => ApiInternalError("Couldn't delete face"))
          _      <- EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.deleted))
        } yield ()
      }

  def faceGetImageBytesLogic(faceId: FaceId) = {
    val byteStream = MediaService.faceRead(faceId)
    for {
      ms        <- ZIO.service[MediaService]
      httpStream = byteStream
                     .mapError(err => ApiInternalError("Couldn't read face"))
                     .provideEnvironment(ZEnvironment(ms))
    } yield (MediaType.ImageJpeg.toString, httpStream)
  }

  val faceContentGetEndpoint =
    secureFaceEndpoint()
      .name("Get face image")
      .summary("Get face image content")
      .get
      .in(path[String]("faceId"))
      .in("content")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(streamBinaryBody(ZioStreams)(CodecFormat.OctetStream()))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawFaceId =>
          extractFaceId(rawFaceId)
            .flatMap(id => addFaceCacheHeader(faceGetImageBytesLogic(id)))
      )

  val faceUpdatePersonEndpoint =
    secureFaceEndpoint()
      .name("Set or update face identified person")
      .summary("Set or update face identified person")
      .put
      .in(path[String]("faceId"))
      .in("person")
      .in(path[String]("personId"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawFaceId, rawPersonId) =>
          for {
            faceId   <- extractFaceId(rawFaceId)
            personId <- extractPersonId(rawPersonId)
            face     <- MediaService
                          .faceGet(faceId)
                          .logError("Couldn't get face")
                          .mapError(err => ApiInternalError("Couldn't get face"))
                          .someOrFail(ApiResourceNotFound("Couldn't find face"))
            person   <- personGetLogic(personId)
            _        <- MediaService
                          .faceUpdate(
                            faceId = faceId,
                            face = face.copy(identifiedPersonId = Some(personId))
                          )
                          .logError("Couldn't update face identified person")
                          .mapError(err => ApiInternalError("Couldn't update face identified person"))
            _        <- EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.updated))

          } yield ()
      )

  val faceDeletePersonEndpoint =
    secureFaceEndpoint()
      .name("Remove face identified person")
      .summary("Remove face identified person")
      .delete
      .in(path[String]("faceId"))
      .in("person")
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawFaceId =>
          for {
            faceId <- extractFaceId(rawFaceId)
            face   <- MediaService
                        .faceGet(faceId)
                        .logError("Couldn't get face")
                        .mapError(err => ApiInternalError("Couldn't get face"))
                        .someOrFail(ApiResourceNotFound("Couldn't find face"))
            _      <- MediaService
                        .faceUpdate(
                          faceId = faceId,
                          face = face.copy(identifiedPersonId = None)
                        )
                        .logError("Couldn't remove face identified person")
                        .mapError(err => ApiInternalError("Couldn't remove delete identified person"))
            _      <- EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.updated))
          } yield ()
      )

  val faceIgnoreSetEndpoint =
    secureFaceEndpoint()
      .name("Ignore inferred face")
      .summary("Mark an inferred face as ignored so it is hidden from the inferred views")
      .put
      .in(path[String]("faceId"))
      .in("ignore")
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawFaceId =>
          for {
            faceId <- extractFaceId(rawFaceId)
            face   <- MediaService
                        .faceGet(faceId)
                        .logError("Couldn't get face")
                        .mapError(err => ApiInternalError("Couldn't get face"))
                        .someOrFail(ApiResourceNotFound("Couldn't find face"))
            _      <- MediaService
                        .faceUpdate(
                          faceId = faceId,
                          face = face.copy(inferredIgnore = Some(true))
                        )
                        .logError("Couldn't ignore inferred face")
                        .mapError(err => ApiInternalError("Couldn't ignore inferred face"))
            _      <- EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.updated))
          } yield ()
      )

  val faceIgnoreDeleteEndpoint =
    secureFaceEndpoint()
      .name("Restore ignored inferred face")
      .summary("Clear the ignored flag of an inferred face so it shows up again in the inferred views")
      .delete
      .in(path[String]("faceId"))
      .in("ignore")
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawFaceId =>
          for {
            faceId <- extractFaceId(rawFaceId)
            face   <- MediaService
                        .faceGet(faceId)
                        .logError("Couldn't get face")
                        .mapError(err => ApiInternalError("Couldn't get face"))
                        .someOrFail(ApiResourceNotFound("Couldn't find face"))
            _      <- MediaService
                        .faceUpdate(
                          faceId = faceId,
                          face = face.copy(inferredIgnore = None)
                        )
                        .logError("Couldn't restore ignored inferred face")
                        .mapError(err => ApiInternalError("Couldn't restore ignored inferred face"))
            _      <- EventBusService.publish(ApiEvent("face", Some(faceId.toString), ApiEventAction.updated))
          } yield ()
      )

  // -------------------------------------------------------------------------------------------------------------------

  // Visual-similarity face clusters, computed offline by the `FaceFeaturesClustering` CLI.

  def faceClustersListLogic: ZStream[MediaService, Throwable, ApiFaceCluster] = {
    ZStream
      .fromIterableZIO(MediaService.faceClusterList())
      .mapZIO { (clusterId, size) =>
        MediaService
          .faceClusterMembers(clusterId)
          .runFold((Option.empty[FaceId], 0L)) { case ((cover, confirmed), face) =>
            (cover.orElse(Some(face.faceId)), if (face.identifiedPersonId.isDefined) confirmed + 1 else confirmed)
          }
          .map { case (cover, confirmed) =>
            ApiFaceCluster(clusterId = clusterId, size = size, coverFaceId = cover, confirmedCount = confirmed)
          }
      }
      .mapError(err => ApiInternalError("Couldn't list face clusters"))
  }

  val faceClustersListEndpoint =
    secureFaceEndpoint(true)
      .name("List face clusters")
      .summary("Stream every cluster of visually similar faces, largest first")
      .in("clusters")
      .get
      .out(
        streamBody(ZioStreams)(ApiFaceCluster.apiFaceClusterSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one FaceCluster JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = faceClustersListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  def faceClusterMembersLogic(clusterId: Int): ZStream[MediaService, Throwable, ApiDetectedFace] = {
    MediaService
      .faceClusterMembers(clusterId)
      .map(face => face.transformInto[ApiDetectedFace])
      .mapError(err => ApiInternalError("Couldn't stream cluster faces"))
  }

  val faceClusterGetEndpoint =
    secureFaceEndpoint(true)
      .name("List faces in a cluster")
      .summary("Stream the faces belonging to one visual-similarity face cluster")
      .in("clusters")
      .in(path[Int]("clusterId"))
      .get
      .out(
        streamBody(ZioStreams)(ApiDetectedFace.apiDetectedFaceSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one DetectedFace JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        clusterId =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = faceClusterMembersLogic(clusterId)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  val adminSynchronizeEndpoint =
    secureAdminEndpoint
      .name("Synchronize start")
      .summary("Start synchronize background operations with all stores content")
      .put
      .in("synchronize")
      .in(query[Option[Int]]("addedThoseLastDays").description("for faster synchronize operations provide how much days back to look for new medias"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv] { user => addedThoseLastDays =>
        MediaService
          .synchronizeStart(addedThoseLastDays)
          .mapError(err => ApiInternalError("Couldn't synchronize"))
          <* EventBusService.publish(ApiEvent("sync", None, ApiEventAction.updated))
      }

  val adminSynchronizeStatusEndpoint =
    secureAdminEndpoint
      .name("Get synchronize status")
      .summary("Get all the details about what's going on with the synchronize operations")
      .get
      .in("synchronize")
      .out(jsonBody[ApiSynchronizeStatus])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv] { user => _ =>
        MediaService
          .synchronizeStatus()
          .map(ApiSynchronizeStatus.fromStatus)
          .mapError(err => ApiInternalError("Couldn't get synchronize status"))
      }

  val adminSynchronizeStopEndpoint =
    secureAdminEndpoint
      .name("Synchronize stop")
      .summary("Ask the running synchronize operations to stop, once the media in progress is done")
      .delete
      .in("synchronize")
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv] { user => _ =>
        MediaService
          .synchronizeStop()
          .mapError(err => ApiInternalError("Couldn't stop synchronize"))
          <* EventBusService.publish(ApiEvent("sync", None, ApiEventAction.updated))
      }

  // -------------------------------------------------------------------------------------------------------------------
  // On-demand maintenance operations (face inference, face clustering, photo clustering), one at a time, see
  // OperationsRunner. Starting or stopping one is a write : the write gate asks for the PIN code.

  val statusForApiOperationBusy = oneOfVariant(StatusCode.Conflict, jsonBody[ApiOperationBusy].description("Another operation is already running"))

  private def operationKind(id: String): IO[ApiResourceNotFound, OperationKind] =
    ZIO.fromOption(OperationKind.fromId(id)).orElseFail(ApiResourceNotFound(s"No operation $id"))

  val adminOperationListEndpoint =
    secureAdminEndpoint
      .name("List operations")
      .summary("The on-demand maintenance operations, what the running one is busy with, and when each last ran")
      .get
      .in("operations")
      .out(jsonBody[List[ApiOperationStatus]])
      .serverLogic[ApiEnv] { user => _ =>
        OperationsRunner.statuses().map(_.map(ApiOperationStatus.fromStatus))
      }

  val adminOperationStartEndpoint =
    secureAdminEndpoint
      .name("Operation start")
      .summary("Start an on-demand maintenance operation in the background : face-inference, face-clustering or media-clustering")
      .put
      .in("operations")
      .in(path[String]("operation"))
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiOperationBusy)
      .serverLogic[ApiEnv] { user => id =>
        for {
          kind <- operationKind(id)
          busy <- OperationsRunner.start(kind)
          _    <- ZIO.foreachDiscard(busy)(running => ZIO.fail(ApiOperationBusy(s"${running.title} is already running")))
        } yield ()
      }

  val adminOperationStopEndpoint =
    secureAdminEndpoint
      .name("Operation stop")
      .summary("Stop a running on-demand maintenance operation")
      .delete
      .in("operations")
      .in(path[String]("operation"))
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .serverLogic[ApiEnv] { user => id =>
        operationKind(id).flatMap(OperationsRunner.stop)
      }

  // -------------------------------------------------------------------------------------------------------------------
  val personListLogic: ZStream[MediaService, Throwable, ApiPerson] = {
    MediaService
      .personList()
      .map(_.transformInto[ApiPerson])
      .mapError(err => ApiInternalError("Couldn't list persons"))
  }

  val personListEndpoint =
    securePersonEndpoint(true)
      .name("List persons")
      .summary("Stream all defined persons")
      .get
      .out(
        streamBody(ZioStreams)(ApiPerson.apiOwnerSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Person JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = personListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  def personCreateLogic(toCreate: ApiPersonCreate): ZIO[ApiEnv, ApiInternalError, ApiPerson] = {
    for {
      person   <- MediaService
                    .personCreate(None, toCreate.firstName, toCreate.lastName, toCreate.birthName, toCreate.birthDate, toCreate.email, toCreate.description)
                    .mapError(err => ApiInternalError("Couldn't create person"))
      apiPerson = person.transformInto[ApiPerson]
      _        <- EventBusService.publish(ApiEvent("person", Some(person.id.toString), ApiEventAction.created))
    } yield apiPerson
  }

  val personCreateEndpoint =
    securePersonEndpoint()
      .name("Create a person")
      .summary("Create a new person")
      .post
      .in(jsonBody[ApiPersonCreate])
      .out(jsonBody[ApiPerson])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => toCreate => personCreateLogic(toCreate))

  def personGetLogic(personId: PersonId): ZIO[ApiEnv, ApiIssue, ApiPerson] = {
    for {
      person   <- MediaService
                    .personGet(personId)
                    .logError("Couldn't get person")
                    .mapError(err => ApiInternalError("Couldn't get person"))
                    .someOrFail(ApiResourceNotFound("Couldn't find person"))
      apiPerson = person.transformInto[ApiPerson]
    } yield apiPerson
  }

  val personGetEndpoint =
    securePersonEndpoint()
      .name("Get person")
      .summary("Get all person information for the given person identifier")
      .get
      .in(path[String]("personId"))
      .out(jsonBody[ApiPerson])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPersonId =>
          extractPersonId(rawPersonId)
            .flatMap(personId => personGetLogic(personId))
      )

  def personUpdateLogic(personId: PersonId, toUpdate: ApiPersonUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    for {
      _ <- MediaService
             .personUpdate(
               personId,
               toUpdate.firstName,
               toUpdate.lastName,
               toUpdate.birthName,
               toUpdate.birthDate,
               toUpdate.email,
               toUpdate.description,
               toUpdate.chosenFaceId
             )
             .logError("Couldn't update person")
             .mapError(err => ApiInternalError("Couldn't update person"))
      _ <- EventBusService.publish(ApiEvent("person", Some(personId.toString), ApiEventAction.updated))
    } yield ()
  }

  val personUpdateEndpoint =
    securePersonEndpoint()
      .name("Update person")
      .summary("Update person configuration for the given person identifier")
      .put
      .in(path[String]("personId"))
      .in(jsonBody[ApiPersonUpdate])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPersonId, toUpdate) =>
          extractPersonId(rawPersonId)
            .flatMap(personId => personUpdateLogic(personId, toUpdate))
      )

  val personUpdateFaceEndpoint =
    securePersonEndpoint()
      .name("Update person face")
      .summary("Update person face for the given person and face identifiers")
      .put
      .in(path[String]("personId"))
      .in("face")
      .in(path[String]("faceId"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPersonId, rawFaceId) =>
          for {
            personId <- extractPersonId(rawPersonId)
            faceId   <- extractFaceId(rawFaceId)
            _        <- MediaService
                          .faceGet(faceId)
                          .logError("Couldn't get face")
                          .mapError(err => ApiInternalError("Couldn't get face"))
                          .someOrFail(ApiResourceNotFound("Couldn't find face"))
            person   <- MediaService
                          .personGet(personId)
                          .logError("Couldn't get person")
                          .mapError(err => ApiInternalError("Couldn't get person"))
                          .someOrFail(ApiResourceNotFound("Couldn't find person"))
            _        <- MediaService
                          .personUpdate(
                            personId = personId,
                            firstName = person.firstName,
                            lastName = person.lastName,
                            birthName = person.birthName,
                            birthDate = person.birthDate,
                            email = person.email,
                            description = person.description,
                            chosenFaceId = Some(faceId)
                          )
                          .logError("Couldn't update person")
                          .mapError(err => ApiInternalError("Couldn't update person"))
            _        <- EventBusService.publish(ApiEvent("person", Some(personId.toString), ApiEventAction.updated))
          } yield ()
      )

  def personDeleteLogic(personId: PersonId): ZIO[ApiEnv, ApiIssue, Unit] = {
    MediaService
      .personDelete(personId)
      .logError("Couldn't delete person")
      .mapError(err => ApiInternalError("Couldn't delete person"))
      <* EventBusService.publish(ApiEvent("person", Some(personId.toString), ApiEventAction.deleted))
  }

  val personDeleteEndpoint =
    securePersonEndpoint()
      .name("Delete person")
      .summary("Delete the person for the given person identifier")
      .delete
      .in(path[String]("personId"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPersonId =>
          extractPersonId(rawPersonId)
            .flatMap(personId => personDeleteLogic(personId))
      )

  def personFaceListLogic(personId: PersonId): ZStream[MediaService, Throwable, ApiDetectedFace] = {
    MediaService
      .personFaceList(personId)
      .map(_.transformInto[ApiDetectedFace])
      .mapError(err => ApiInternalError(s"Couldn't list person faces for ${personId}"))
  }

  val personFaceListEndpoint =
    securePersonEndpoint()
      .name("List person faces")
      .summary("Stream all defined person faces")
      .get
      .in(path[String]("personId"))
      .in("faces")
      .get
      .out(
        streamBody(ZioStreams)(ApiDetectedFace.apiDetectedFaceSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Person JSON object per line)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPersonId =>
          for {
            personId  <- extractPersonId(rawPersonId)
            ms        <- ZIO.service[MediaService]
            byteStream = personFaceListLogic(personId)
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  def bagGetLogic(bagId: BagId): ZIO[ApiEnv, ApiIssue, ApiBag] = {
    val logic = for {
      bag   <- MediaService
                 .bagGet(bagId)
                 .logError("Couldn't get bag")
                 .mapError(err => ApiInternalError("Couldn't get bag"))
                 .someOrFail(ApiResourceNotFound("Couldn't find bag"))
      taoBag = bag.transformInto[ApiBag]
    } yield taoBag

    logic
  }

  val bagGetEndpoint =
    secureBagEndpoint()
      .name("Get bag")
      .summary("Get all bag information for the given bag identifier")
      .get
      .in(path[String]("bagId"))
      .out(jsonBody[ApiBag])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawBagId =>
          extractBagId(rawBagId)
            .flatMap(id => bagGetLogic(id))
      )

  def bagUpdateLogic(bagId: BagId, toUpdate: ApiBagUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    val logic = for {
      bag <- MediaService
               .bagGet(bagId)
               .logError("Couldn't get bag")
               .mapError(err => ApiInternalError("Couldn't get bag"))
               .someOrFail(ApiResourceNotFound("Couldn't find bag"))
      _   <- MediaService
               .bagUpdate(
                 bagId,
                 name = toUpdate.name,
                 description = toUpdate.description,
                 location = toUpdate.location.transformInto[Option[Location]],
                 timestamp = toUpdate.timestamp,
                 coverOriginalId = bag.originalId,
                 publishedOn = toUpdate.publishedOn,
                 keywords = toUpdate.keywords
               )
               .logError("Couldn't update bag")
               .mapError(err => ApiInternalError("Couldn't update bag"))
      _   <- EventBusService.publish(ApiEvent("bag", Some(bagId.toString), ApiEventAction.updated))
    } yield ()

    logic
  }

  val bagUpdateEndpoint =
    secureBagEndpoint()
      .name("Update bag")
      .summary("Update bag configuration for the given bag identifier")
      .put
      .in(path[String]("bagId"))
      .in(jsonBody[ApiBagUpdate])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawBagId, toUpdate) =>
          extractBagId(rawBagId)
            .flatMap(bagId => bagUpdateLogic(bagId, toUpdate))
      )

  val bagUpdateCoverEndpoint =
    secureBagEndpoint()
      .name("Update bag image cover")
      .summary("Update bag image cover for the given bag and original identifiers")
      .put
      .in(path[String]("bagId"))
      .in("cover")
      .in(path[String]("mediaAccessKey"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawBagId, rawMediaAccessKey) =>
          for {
            bagId          <- extractBagId(rawBagId)
            mediaAccessKey <- extractMediaAccessKey(rawMediaAccessKey)
            bag            <- MediaService
                                .bagGet(bagId)
                                .logError("Couldn't get bag")
                                .mapError(err => ApiInternalError("Couldn't get bag"))
                                .someOrFail(ApiResourceNotFound("Couldn't find bag"))
            media          <- mediaGetLogic(mediaAccessKey)
            _              <- MediaService
                                .bagUpdate(
                                  bagId = bagId,
                                  name = bag.name,
                                  description = bag.description,
                                  location = bag.location,
                                  timestamp = bag.timestamp,
                                  coverOriginalId = Some(media.original.id),
                                  publishedOn = bag.publishedOn,
                                  keywords = bag.keywords
                                )
                                .logError("Couldn't update bag")
                                .mapError(err => ApiInternalError("Couldn't update bag"))
            _              <- EventBusService.publish(ApiEvent("bag", Some(bagId.toString), ApiEventAction.updated))

          } yield ()
      )

  val bagListLogic: ZStream[MediaService, Throwable, ApiBag] = {
    MediaService
      .bagList()
      .map(bag => bag.transformInto[ApiBag])
      .mapError(err => ApiInternalError("Couldn't list bags"))
  }

  // Bags are add-only: created/maintained by the sync process and never deleted
  // through the API (a media always belongs to exactly one directory-backed bag).

  val bagListEndpoint =
    secureBagEndpoint(true)
      .name("List bags")
      .summary("Stream all defined bags")
      .get
      .out(
        streamBody(ZioStreams)(ApiBag.apiBagSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Bag JSON object per line)")
          // .schema(summon[Schema[List[ApiBag]]])
      ) // TODO how to provide information about the fact we want NDJSON output of ApiBag ?
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = bagListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  // -------------------------------------------------------------------------------------------------------------------

  def portfolio2Api(portfolio: Portfolio): ApiPortfolio =
    ApiPortfolio(
      id = portfolio.id,
      name = portfolio.name,
      description = portfolio.description,
      assetCount = portfolio.assets.size,
      assets = portfolio.assets.map(_.transformInto[ApiAsset])
    )

  val portfolioListLogic: ZStream[MediaService, Throwable, ApiPortfolio] = {
    MediaService
      .portfolioList()
      .map(portfolio2Api)
      .mapError(err => ApiInternalError("Couldn't list portfolios"))
  }

  val portfolioListEndpoint =
    securePortfolioEndpoint(true)
      .name("List portfolios")
      .summary("Stream all defined portfolios")
      .get
      .out(
        streamBody(ZioStreams)(ApiPortfolio.apiPortfolioSchema, NdJson, Some(StandardCharsets.UTF_8))
          .description("NDJSON (one Portfolio JSON object per line, assets included)")
      )
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            ms        <- ZIO.service[MediaService]
            byteStream = portfolioListLogic
                           .map(writeToString(_))
                           .intersperse("\n")
                           .via(ZPipeline.utf8Encode)
                           .provideEnvironment(ZEnvironment(ms))
          } yield byteStream
      )

  def portfolioGetLogic(portfolioId: PortfolioId): ZIO[ApiEnv, ApiIssue, ApiPortfolio] = {
    for {
      portfolio <- MediaService
                     .portfolioGet(portfolioId)
                     .logError("Couldn't get portfolio")
                     .mapError(err => ApiInternalError("Couldn't get portfolio"))
                     .someOrFail(ApiResourceNotFound("Couldn't find portfolio"))
    } yield portfolio2Api(portfolio)
  }

  val portfolioGetEndpoint =
    securePortfolioEndpoint()
      .name("Get portfolio")
      .summary("Get a portfolio with all its assets")
      .get
      .in(path[String]("portfolioId"))
      .out(jsonBody[ApiPortfolio])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioGetLogic)
      )

  def portfolioCreateLogic(toCreate: ApiPortfolioCreate): ZIO[ApiEnv, ApiInternalError, ApiPortfolio] = {
    for {
      created <- MediaService
                   .portfolioCreate(toCreate.name, toCreate.description)
                   .logError("Couldn't create portfolio")
                   .orElseFail(ApiInternalError("Couldn't create portfolio"))
      _       <- EventBusService.publish(ApiEvent("portfolio", Some(created.id.toString), ApiEventAction.created))
    } yield portfolio2Api(created)
  }

  val portfolioCreateEndpoint =
    securePortfolioEndpoint()
      .name("Create portfolio")
      .summary("Create a new portfolio")
      .post
      .in(jsonBody[ApiPortfolioCreate])
      .out(jsonBody[ApiPortfolio])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => toCreate => portfolioCreateLogic(toCreate))

  def portfolioUpdateLogic(portfolioId: PortfolioId, toUpdate: ApiPortfolioUpdate): ZIO[ApiEnv, ApiIssue, Unit] = {
    for {
      _ <- MediaService
             .portfolioUpdate(portfolioId, toUpdate.name, toUpdate.description)
             .logError("Couldn't update portfolio")
             .mapError(err => ApiInternalError("Couldn't update portfolio"))
             .someOrFail(ApiResourceNotFound("Couldn't find portfolio"))
      _ <- EventBusService.publish(ApiEvent("portfolio", Some(portfolioId.toString), ApiEventAction.updated))
    } yield ()
  }

  val portfolioUpdateEndpoint =
    securePortfolioEndpoint()
      .name("Update portfolio")
      .summary("Update portfolio name and description")
      .put
      .in(path[String]("portfolioId"))
      .in(jsonBody[ApiPortfolioUpdate])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPortfolioId, toUpdate) =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioUpdateLogic(_, toUpdate))
      )

  def portfolioDeleteLogic(portfolioId: PortfolioId): ZIO[ApiEnv, ApiIssue, Unit] = {
    MediaService
      .portfolioDelete(portfolioId)
      .logError("Couldn't delete portfolio")
      .orElseFail(ApiInternalError("Couldn't delete portfolio"))
      <* EventBusService.publish(ApiEvent("portfolio", Some(portfolioId.toString), ApiEventAction.deleted))
  }

  val portfolioDeleteEndpoint =
    securePortfolioEndpoint()
      .name("Delete portfolio")
      .summary("Delete the portfolio and all its assets")
      .delete
      .in(path[String]("portfolioId"))
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioDeleteLogic)
      )

  def portfolioAssetAddLogic(portfolioId: PortfolioId, toAdd: ApiAsset): ZIO[ApiEnv, ApiIssue, ApiAsset] = {
    for {
      asset <- ZIO.succeed(toAdd.transformInto[Asset])
      added <- MediaService
                 .portfolioAssetAdd(portfolioId, asset)
                 .logError("Couldn't add portfolio asset")
                 .mapError {
                   case _: fr.janalyse.sotohp.service.ServiceUserIssue => ApiResourceNotFound("Couldn't find portfolio")
                   case _                                              => ApiInternalError("Couldn't add portfolio asset")
                 }
      _     <- EventBusService.publish(ApiEvent("portfolio", Some(portfolioId.toString), ApiEventAction.updated))
    } yield added.transformInto[ApiAsset]
  }

  val portfolioAssetAddEndpoint =
    securePortfolioEndpoint()
      .name("Add asset to portfolio")
      .summary("Add a photo (optionally cropped) to the portfolio")
      .post
      .in(path[String]("portfolioId"))
      .in("asset")
      .in(jsonBody[ApiAsset])
      .out(jsonBody[ApiAsset])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPortfolioId, toAdd) =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioAssetAddLogic(_, toAdd))
      )

  def portfolioAssetUpdateLogic(portfolioId: PortfolioId, toUpdate: ApiAssetUpdate): ZIO[ApiEnv, ApiIssue, ApiAsset] = {
    for {
      oldAsset <- ZIO.succeed(toUpdate.oldAsset.transformInto[Asset])
      newAsset <- ZIO.succeed(toUpdate.newAsset.transformInto[Asset])
      updated  <- MediaService
                    .portfolioAssetUpdate(portfolioId, oldAsset, newAsset)
                    .logError("Couldn't update portfolio asset")
                    .mapError(err => ApiInternalError("Couldn't update portfolio asset"))
                    .someOrFail(ApiResourceNotFound("Asset not found in portfolio"))
      _        <- EventBusService.publish(ApiEvent("portfolio", Some(portfolioId.toString), ApiEventAction.updated))
    } yield updated.transformInto[ApiAsset]
  }

  val portfolioAssetUpdateEndpoint =
    securePortfolioEndpoint()
      .name("Update asset in portfolio")
      .summary("Replace an existing asset with an updated one (description and/or crop region)")
      .put
      .in(path[String]("portfolioId"))
      .in("asset")
      .in(jsonBody[ApiAssetUpdate])
      .out(jsonBody[ApiAsset])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPortfolioId, toUpdate) =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioAssetUpdateLogic(_, toUpdate))
      )

  def portfolioAssetRemoveLogic(portfolioId: PortfolioId, toRemove: ApiAsset): ZIO[ApiEnv, ApiIssue, Unit] = {
    for {
      asset   <- ZIO.succeed(toRemove.transformInto[Asset])
      removed <- MediaService
                   .portfolioAssetRemove(portfolioId, asset)
                   .logError("Couldn't remove portfolio asset")
                   .orElseFail(ApiInternalError("Couldn't remove portfolio asset"))
      _       <- ZIO.fail(ApiResourceNotFound("Asset not found in portfolio")).when(!removed)
      _       <- EventBusService.publish(ApiEvent("portfolio", Some(portfolioId.toString), ApiEventAction.updated))
    } yield ()
  }

  val portfolioAssetRemoveEndpoint =
    securePortfolioEndpoint()
      .name("Remove asset from portfolio")
      .summary("Remove a specific asset from the portfolio (exact match on originalId + selectedBox)")
      .delete
      .in(path[String]("portfolioId"))
      .in("asset")
      .in(jsonBody[ApiAsset])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawPortfolioId, toRemove) =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(portfolioAssetRemoveLogic(_, toRemove))
      )

  // -------------------------------------------------------------------------------------------------------------------
  // Portfolio asset thumbnails : cropped and turned server side, kept on disk (AssetThumbnails)

  def parseAssetBox(raw: Option[String]): IO[ApiIssue, Option[BoundingBox]] =
    raw.map(_.trim).filter(_.nonEmpty) match {
      case None       => ZIO.none
      case Some(text) =>
        ZIO
          .attempt(text.split(",").map(_.trim.toDouble).toList)
          .collect(()) { case List(x, y, w, h) if Seq(x, y, w, h).forall(v => v >= 0d && v <= 1d) => BoundingBox(XAxis(x), YAxis(y), BoxWidth(w), BoxHeight(h)) }
          .mapBoth(_ => ApiInvalidOrMissingInput("Invalid box, expected x,y,width,height fractions"), Some(_))
    }

  val portfolioAssetThumbnailEndpoint =
    securePortfolioEndpoint()
      .name("Get portfolio asset thumbnail")
      .summary("A small JPEG of a portfolio asset, cropped to its box and turned as the photo is shown")
      .get
      .in("asset")
      .in(path[UUID]("originalId"))
      .in("thumbnail")
      .in(query[Option[String]]("box").description("the asset selected box, as x,y,width,height fractions"))
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(byteArrayBody)
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        (rawOriginalId, rawBox) =>
          for {
            originalId <- extractOriginalId(rawOriginalId)
            box        <- parseAssetBox(rawBox)
            config     <- ApiConfig.config.orDie
            bytes      <- AssetThumbnails
                            .thumbnail(originalId, box)
                            .logError("Couldn't render portfolio asset thumbnail")
                            .mapError(_ => ApiInternalError("Couldn't render portfolio asset thumbnail"))
                            .someOrFail(ApiResourceNotFound("No image for this asset yet"))
          } yield (MediaType.ImageJpeg.toString, s"private, max-age=${config.cacheMaxAgeSeconds}", bytes)
      )

  // -------------------------------------------------------------------------------------------------------------------
  // Portfolio publication on erahs : once published, the album follows the portfolio changes by itself (ErahsSyncService)

  def erahsIssue(what: String)(err: Throwable): ApiIssue = err match {
    case _: java.util.NoSuchElementException => ApiResourceNotFound(err.getMessage)
    case _: fr.janalyse.sotohp.api.erahs.ErahsNotConfigured => ApiInvalidOrMissingInput(err.getMessage)
    case _                         => ApiInternalError(s"$what : ${err.getMessage}")
  }

  val portfolioErahsGetEndpoint =
    securePortfolioEndpoint()
      .name("Get portfolio erahs publication")
      .summary("Where and how the portfolio is published on erahs")
      .get
      .in(path[String]("portfolioId"))
      .in("erahs")
      .out(jsonBody[ApiErahsPublication])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(id => ErahsSyncService.status(id).logError("Couldn't get erahs publication").mapError(erahsIssue("Couldn't get erahs publication")))
      )

  val portfolioErahsPublishEndpoint =
    securePortfolioEndpoint()
      .name("Publish portfolio on erahs")
      .summary("Create the erahs album of the portfolio (when not already done) and sync it in the background")
      .post
      .in(path[String]("portfolioId"))
      .in("erahs")
      .out(jsonBody[ApiErahsPublication])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(id =>
              ErahsSyncService.publish(id).logError("Couldn't publish portfolio on erahs").mapError(erahsIssue("Couldn't publish on erahs"))
                <* EventBusService.publish(ApiEvent("erahs", Some(id.toString), ApiEventAction.created))
            )
      )

  val portfolioErahsSyncEndpoint =
    securePortfolioEndpoint()
      .name("Sync portfolio erahs publication")
      .summary("Bring the erahs album back in step with the portfolio, in the background (repair)")
      .post
      .in(path[String]("portfolioId"))
      .in("erahs")
      .in("sync")
      .out(jsonBody[ApiErahsPublication])
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiResourceNotFound)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(id => ErahsSyncService.resync(id).logError("Couldn't sync erahs publication").mapError(erahsIssue("Couldn't sync on erahs")))
      )

  val portfolioErahsRemoveEndpoint =
    securePortfolioEndpoint()
      .name("Remove portfolio erahs publication")
      .summary("Delete the erahs album of the portfolio; the portfolio itself is kept")
      .delete
      .in(path[String]("portfolioId"))
      .in("erahs")
      .errorOutVariantPrepend(statusForApiInternalError)
      .errorOutVariantPrepend(statusForApiInvalidRequestError)
      .serverLogic[ApiEnv](user =>
        rawPortfolioId =>
          extractPortfolioId(rawPortfolioId)
            .flatMap(id => ErahsSyncService.remove(id).logError("Couldn't remove erahs publication").mapError(erahsIssue("Couldn't remove the erahs album")))
      )

  // -------------------------------------------------------------------------------------------------------------------
  val serviceStatusLogic = ZIO.succeed(ApiStatus(alive = true))

  val serviceStatusEndpoint =
    secureSystemEndpoint
      .name("Service status")
      .summary("Get the service status")
      .description("Returns the service status, can also be used as a health check end point for monitoring purposes")
      .get
      .in("status")
      .out(jsonBody[ApiStatus])
      .serverLogic[ApiEnv](user => _ => serviceStatusLogic)

  // -------------------------------------------------------------------------------------------------------------------
  val serviceInfoLogic = for {
    originalsCount <- MediaService
                        .originalCount()
                        .logError
                        .mapError(err => ApiInternalError("Couldn't get originals count"))
  } yield ApiInfo(
    authors = List("@crodav"),
    version = "0.1",
    message = "Enjoy your photos/videos",
    originalsCount = originalsCount
  )

  val serviceInfoEndpoint =
    secureSystemEndpoint
      .name("Service global information")
      .summary("Get information and some global statistics")
      .description("Returns service global information such as release information, authors and global statistics")
      .get
      .in("info")
      .out(jsonBody[ApiInfo])
      .errorOutVariantPrepend(statusForApiInternalError)
      .serverLogic[ApiEnv](user => _ => serviceInfoLogic)

  val serviceClientConfigEndpoint =
    systemEndpoint.get
      .in("config")
      .out(jsonBody[ApiClientConfig])
      .zServerLogic[ApiEnv] { _ =>
        for {
          config <- ApiConfig.config.orDie // .mapError(err => ApiInternalError("Couldn't get client configuration"))
          auth    = config.auth
          issuer  = auth.issuer
          parts   = issuer.split("/realms/")
        } yield {
          val (url, realm) = if (parts.length >= 2) {
            (parts(0), parts(1))
          } else {
            ("http://127.0.0.1:8081", "sotohp")
          }
          ApiClientConfig(
            auth = ApiClientAuth(
              enabled = auth.enabled,
              url = url,
              realm = realm,
              clientId = auth.clientId
            )
          )
        }
      }

  // -------------------------------------------------------------------------------------------------------------------
  // Server-Sent Events stream of entity change notifications (create/update/delete), so every
  // connected client can invalidate/refetch what it's showing instead of polling or requiring a
  // manual reload. Mirrors the NDJSON streaming wiring used elsewhere (e.g. ownerListEndpoint)
  // but with one line per SSE frame instead of one JSON object per line, plus a periodic
  // heartbeat comment so idle proxies/load balancers don't time the connection out.
  val eventsHeartbeatInterval = 20.seconds

  val eventsEndpoint =
    secureSystemEndpoint
      .name("Live update events")
      .summary("SSE stream of entity change notifications so connected clients can stay live without polling/reloading")
      .get
      .in("events")
      .out(header[String]("Content-Type"))
      .out(header[String]("Cache-Control"))
      .out(streamBinaryBody(ZioStreams)(EventStream))
      .serverLogic[ApiEnv](user =>
        _ =>
          for {
            eb          <- ZIO.service[EventBusService]
            heartbeat    = ZStream.tick(eventsHeartbeatInterval).as(": ping\n\n")
            frameStream  = eb.events.map(event => s"data: ${writeToString(event)}\n\n")
            byteStream   = frameStream
                             .merge(heartbeat)
                             .via(ZPipeline.utf8Encode)
          } yield (EventStream.mediaType.toString, "no-cache", byteStream)
      )

  // -------------------------------------------------------------------------------------------------------------------
  // The write lock : on top of the authentication, every write operation (POST, PUT, DELETE) needs this browser or
  // script to be unlocked with the PIN code first, for a fixed time (security/WriteLockService). Browsers keep the
  // token in an HttpOnly cookie, scripts send it in the X-Sotohp-Unlock header. The check itself is `writeGate`,
  // in front of every route, so that a new write endpoint cannot be forgotten.
  val lockEndpoint =
    endpoint
      .in("api")
      .tag("Write lock")
      .securityIn(SecureEndpoints.bearerAuth)
      .errorOut(securityError)
      .zServerSecurityLogic(securityLogic)

  val unlockTokenIn =
    cookie[Option[String]](WriteLockService.CookieName)
      .schema(_.hidden(true))
      .and(header[Option[String]](WriteLockService.HeaderName).description("the token of an unlock, for the scripts"))
      .map((fromCookie, fromHeader) => fromCookie.filter(_.nonEmpty).orElse(fromHeader))(token => (token, None))

  def unlockCookie(content: String, maxAge: Long): sttp.model.headers.CookieValueWithMeta =
    sttp.model.headers.CookieValueWithMeta.unsafeApply(
      value = content,
      maxAge = Some(maxAge),
      path = Some("/"),
      httpOnly = true,
      sameSite = Some(sttp.model.headers.Cookie.SameSite.Strict)
    )

  def writeLockStatus(subject: String, token: Option[String]): URIO[WriteLockService, ApiWriteLock] =
    ZIO.serviceWithZIO[WriteLockService] { lock =>
      if (!lock.enabled) ZIO.succeed(ApiWriteLock(enabled = false, unlocked = true, expiresAt = None))
      else
        for {
          expiry     <- ZIO.foreach(token)(lock.check(_, subject)).map(_.flatten)
          defaultPin <- lock.isDefaultPin
        } yield ApiWriteLock(enabled = true, unlocked = expiry.isDefined, expiresAt = expiry.map(_.atOffset(java.time.ZoneOffset.UTC)), defaultPin = defaultPin)
    }

  /** An unlock given : the cookie for browsers, the token in the answer for scripts. */
  def unlockGranted(granted: WriteLockToken): ZIO[WriteLockService, Nothing, (Option[sttp.model.headers.CookieValueWithMeta], ApiWriteLock)] =
    ZIO.serviceWithZIO[WriteLockService](_.isDefaultPin).map { defaultPin =>
      val status = ApiWriteLock(true, true, Some(granted.expiresAt.atOffset(java.time.ZoneOffset.UTC)), defaultPin, Some(granted.token))
      (Some(unlockCookie(granted.token, granted.ttl.toSeconds)), status)
    }

  def writeLockIssue(issue: WriteLockIssue): ApiIssue = issue match {
    case PinIssue(TooManyAttempts(until)) => ApiTooManyAttempts(s"Too many PIN code attempts, try again after $until")
    case PinIssue(InvalidNewPin(message)) => ApiInvalidPin(message)
    case PinIssue(WrongPin)               => ApiWrongPin("Wrong PIN code")
    case WriteLockDisabled                => ApiInvalidPin("The write lock is disabled")
  }

  val writeLockStatusEndpoint =
    lockEndpoint
      .name("Write lock status")
      .summary("Whether the write operations are accepted from this browser or script, and until when")
      .get
      .in("lock")
      .in(unlockTokenIn)
      .out(jsonBody[ApiWriteLock])
      .serverLogic[ApiEnv](user => token => writeLockStatus(user.subject, token))

  val writeUnlockEndpoint =
    lockEndpoint
      .name("Unlock writes")
      .summary("Accept the write operations from this browser or script for a while, given the PIN code")
      .description(
        "A wrong PIN code is answered after a second; the attempts are limited per minute, and after too many wrong ones in a row nobody can unlock for a while"
      )
      .post
      .in("unlock")
      .in(jsonBody[ApiUnlock])
      .out(setCookieOpt(WriteLockService.CookieName))
      .out(jsonBody[ApiWriteLock])
      .errorOutVariantPrepend(oneOfVariant(StatusCode.TooManyRequests, jsonBody[ApiTooManyAttempts].description("Too many PIN code attempts")))
      .errorOutVariantPrepend(oneOfVariant(StatusCode.Forbidden, jsonBody[ApiWrongPin].description("Wrong PIN code")))
      .serverLogic[ApiEnv] { user => unlock =>
        ZIO.serviceWithZIO[WriteLockService] { lock =>
          if (!lock.enabled) ZIO.succeed((None, ApiWriteLock(enabled = false, unlocked = true, expiresAt = None)))
          else lock.unlock(unlock.pin, user.subject).mapError(writeLockIssue).flatMap(unlockGranted)
        }
      }

  val writePinChangeEndpoint =
    lockEndpoint
      .name("Change the PIN code")
      .summary("A new PIN code, given the current one: every other unlock ends, this browser or script stays unlocked")
      .description("The PIN code is 0000 at first start. The attempts are limited as for an unlock")
      .put
      .in("lock")
      .in("pin")
      .in(jsonBody[ApiPinChange])
      .out(setCookieOpt(WriteLockService.CookieName))
      .out(jsonBody[ApiWriteLock])
      .errorOutVariantPrepend(oneOfVariant(StatusCode.BadRequest, jsonBody[ApiInvalidPin].description("Unsuitable new PIN code")))
      .errorOutVariantPrepend(oneOfVariant(StatusCode.TooManyRequests, jsonBody[ApiTooManyAttempts].description("Too many PIN code attempts")))
      .errorOutVariantPrepend(oneOfVariant(StatusCode.Forbidden, jsonBody[ApiWrongPin].description("Wrong current PIN code")))
      .serverLogic[ApiEnv] { user => change =>
        ZIO.serviceWithZIO[WriteLockService](_.changePin(change.current, change.next, user.subject).mapError(writeLockIssue).flatMap(unlockGranted))
      }

  val writeLockEndpoint =
    lockEndpoint
      .name("Lock writes")
      .summary("Refuse the write operations from this browser again, until the next unlock")
      .post
      .in("lock")
      .out(setCookieOpt(WriteLockService.CookieName))
      .out(jsonBody[ApiWriteLock])
      .serverLogic[ApiEnv] { user => _ =>
        ZIO.serviceWith[WriteLockService] { lock =>
          (Some(unlockCookie("", 0)), ApiWriteLock(enabled = lock.enabled, unlocked = !lock.enabled, expiresAt = None))
        }
      }

  private val writeMethods: Set[zio.http.Method] = Set(zio.http.Method.POST, zio.http.Method.PUT, zio.http.Method.DELETE, zio.http.Method.PATCH)
  private val lockPaths    = Set("/api/unlock", "/api/lock", "/api/lock/pin")

  /** Who is asking, for the tokens are given to one user. None when the authentication fails : the route answers it. */
  private def requestSubject(request: zio.http.Request): URIO[SecurityService, Option[String]] =
    ApiConfig.config.orDie.flatMap { config =>
      if (!config.auth.enabled) ZIO.some("anonymous")
      else {
        val bearer = request
          .rawHeader("Authorization")
          .map(_.stripPrefix("Bearer ").stripPrefix("bearer ").trim)
          .orElse(request.url.queryParams.getAll("token").headOption)
        ZIO.foreach(bearer.filter(_.nonEmpty))(SecurityService.validateToken(_).map(_.subject).option).map(_.flatten)
      }
    }

  private val writesLockedResponse =
    zio.http
      .Response(
        status = zio.http.Status.Locked,
        body = zio.http.Body.fromString(writeToString(ApiWritesLocked("Write operations are locked, unlock them with the PIN code")))
      )
      .addHeader(zio.http.Header.ContentType(zio.http.MediaType.application.json))

  /** In front of every route : a write operation without a valid unlock token is answered 423 Locked. */
  val writeGate: zio.http.HandlerAspect[WriteLockService & SecurityService, Unit] =
    zio.http.HandlerAspect.interceptIncomingHandler(
      zio.http.Handler.fromFunctionZIO[zio.http.Request] { (request: zio.http.Request) =>
        val path    = request.url.path.encode.stripSuffix("/")
        val guarded = writeMethods.contains(request.method) && path.startsWith("/api/") && !lockPaths.contains(path)
        ZIO.serviceWithZIO[WriteLockService] { lock =>
          if (!guarded || !lock.enabled) ZIO.succeed((request, ()))
          else
            for {
              subject  <- requestSubject(request)
              token     = request.cookie(WriteLockService.CookieName).map(_.content).filter(_.nonEmpty).orElse(request.rawHeader(WriteLockService.HeaderName))
              unlocked <- subject match {
                            case None          => ZIO.succeed(true) // not authenticated : the route itself refuses it
                            case Some(subject) => ZIO.foreach(token)(lock.check(_, subject)).map(_.flatten.isDefined)
                          }
              _        <- ZIO.unless(unlocked)(ZIO.fail(writesLockedResponse))
            } yield (request, ())
        }
      }
    )

  // -------------------------------------------------------------------------------------------------------------------
  val apiRoutes = List(
    // -------------------------
    writeLockStatusEndpoint,
    writeUnlockEndpoint,
    writeLockEndpoint,
    writePinChangeEndpoint,
    // -------------------------
    eventsEndpoint,
    // -------------------------
    mediaLocationListEndpoint,
    mediaListEndpoint,
    mediaStreamEndpoint,
    mediaTimelineEndpoint,
    mediaClustersListEndpoint,
    mediaClusterGetEndpoint,
    mediaSelectEndpoint,
    mediaGetEndpoint,
    mediaSimilarEndpoint,
    mediaSearchEndpoint,
    mediaUpdateEndpoint,
    mediaUpdateStarredEndpoint,
    mediaAutoDescriptionRecomputeEndpoint,
    mediaContentGetOriginalEndpoint,
    mediaContentGetNormalizedEndpoint,
    mediaContentGetMiniatureEndpoint,
    mediaContentGetTileEndpoint,
    // -------------------------
    mediaFacesGetEndpoint,
    // -------------------------
    faceListEndpoint,
    faceCreateEndpoint,
    faceGetEndpoint,
    faceDeleteEndpoint,
    faceContentGetEndpoint,
    faceUpdatePersonEndpoint,
    faceDeletePersonEndpoint,
    faceIgnoreSetEndpoint,
    faceIgnoreDeleteEndpoint,
    faceClustersListEndpoint,
    faceClusterGetEndpoint,
    // -------------------------
    personListEndpoint,
    personCreateEndpoint,
    personGetEndpoint,
    personUpdateEndpoint,
    personUpdateFaceEndpoint,
    personDeleteEndpoint,
    personFaceListEndpoint,
    // -------------------------
    bagListEndpoint,
    bagGetEndpoint,
    bagUpdateEndpoint,
    bagUpdateCoverEndpoint,

    portfolioListEndpoint,
    portfolioCreateEndpoint,
    portfolioGetEndpoint,
    portfolioUpdateEndpoint,
    portfolioDeleteEndpoint,
    portfolioAssetAddEndpoint,
    portfolioAssetUpdateEndpoint,
    portfolioAssetRemoveEndpoint,
    portfolioAssetThumbnailEndpoint,
    portfolioErahsGetEndpoint,
    portfolioErahsPublishEndpoint,
    portfolioErahsSyncEndpoint,
    portfolioErahsRemoveEndpoint,
    // -------------------------
    ownerCreateEndpoint,
    ownerListEndpoint,
    ownerGetEndpoint,
    ownerUpdateEndpoint,
    ownerUpdateCoverEndpoint,
    // -------------------------
    storeCreateEndpoint,
    storeListEndpoint,
    storeGetEndpoint,
    storeUpdateEndpoint,
    // -------------------------
    stateGetEndpoint,
    // -------------------------
    adminSynchronizeEndpoint,
    adminSynchronizeStatusEndpoint,
    adminSynchronizeStopEndpoint,
    adminOperationListEndpoint,
    adminOperationStartEndpoint,
    adminOperationStopEndpoint,
    // -------------------------
    serviceStatusEndpoint,
    serviceInfoEndpoint,
    serviceClientConfigEndpoint
  )

  def apiDocRoutes =
    SwaggerInterpreter()
      .fromServerEndpoints(
        apiRoutes,
        Info(title = "SOTOHP API", version = "1.0", description = Some("Medias management software by @crodav"))
      )

  val staticHeaders = List(
    Header.cacheControl(
      CacheDirective.MaxAge(FiniteDuration(15, TimeUnit.MINUTES))
    )
  )

  // Two web user interfaces are served : the web app (web-app/, a Vite build) at the root, and the classic one, described
  // below, under /old, from the directory of the same name inside the web app's. The web app was under /app at first :
  // these addresses lead to the new ones.
  //
  // The classic UI is a Next.js static export (`next build` with output: 'export'): a whole directory
  // tree (per-route index.html, hashed _next/ assets, public/ files including
  // service-worker.js) rather than a handful of fixed names. One generic recursive static-file
  // endpoint rooted at its directory, using Files' own `defaultFile` SPA fallback (serves its
  // index.html — with a normal 200 — for any path that isn't a real exported file) replaces the
  // old per-path list plus its hand-rolled fallback endpoint. Both HEAD and GET are exposed: Next's
  // <Link> prefetching HEADs a route before fetching it, which a GET-only endpoint answers with 405.
  //
  // Deployed, the UI comes from the nix store, where every file is dated 1970 : tapir's default ETag (modification
  // time and size) stayed the same across deploys for a rebuilt file of unchanged size - Next's hashed names are
  // fixed length - so browsers kept old pages and route payloads pointing at chunks gone with the previous build
  // (tabs that no longer switched). The ETag is the file's content hash instead, computed once per file. A missing
  // file (a name with an extension, or anything under _next/) is a 404, not the SPA fallback page : answering HTML
  // for a script broke the navigation silently. The cache headers come with `uiCacheControl`.
  def htmlStaticAssets(uiBaseDir: String): List[ZServerEndpoint[ApiEnv, Any]] = {
    def assets(prefix: EndpointInput[Unit], base: Path) = {
      val options = FilesOptions
        .default[Task]
        .defaultFile(List("index.html"))
        .calculateETag(uiFileETag)
        .fileFilter(segments => !uiMissingFile(base, segments))
      staticFilesServerEndpoints[Task](prefix)(base.toString, options).map(_.widen[ApiEnv])
    }
    val base    = Path.of(uiBaseDir)
    val classic = base.resolve(classicPrefix)
    // its own endpoint, before the root's : a route of the classic UI falls back on its own page, not on the web app's
    formerWebAppEndpoint.widen[ApiEnv] :: (if (Files.isDirectory(classic)) assets(classicPrefix, classic) else Nil) ++ assets(emptyInput, base)
  }

  val classicPrefix = "old"

  /** The address, now at the root, of what was under /app. */
  def formerWebAppTarget(segments: List[String], query: sttp.model.QueryParams): String = {
    // no empty segment : "//name" would be another site
    val path = segments.filter(_.nonEmpty).map(segment => sttp.model.Uri.PathSegment(segment).encoding(segment)).mkString("/", "/", "")
    if (query.toSeq.isEmpty) path else s"$path?${query.toString}"
  }

  val formerWebAppEndpoint: ZServerEndpoint[Any, Any] =
    endpoint.get
      .in("app" / paths)
      .in(queryParams)
      .out(statusCode(StatusCode.PermanentRedirect))
      .out(header[String]("Location"))
      .zServerLogic((segments, query) => ZIO.succeed(formerWebAppTarget(segments, query)))

  private val uiFileDigests = new java.util.concurrent.ConcurrentHashMap[String, String]()

  def uiFileETag(range: Option[sttp.tapir.RangeValue])(url: java.net.URL): Task[Option[sttp.model.headers.ETag]] =
    ZIO.attemptBlocking {
      val connection = url.openConnection()
      val key        = s"$url|${connection.getLastModified}|${connection.getContentLengthLong}" // a dev rebuild changes them
      val digest     = uiFileDigests.computeIfAbsent(
        key,
        _ => {
          val bytes = scala.util.Using.resource(url.openStream())(_.readAllBytes())
          java.security.MessageDigest.getInstance("SHA-256").digest(bytes).take(16).map("%02x".format(_)).mkString
        }
      )
      Some(sttp.model.headers.ETag(range.fold(digest)(r => s"$digest-${r.start.getOrElse(0L)}-${r.end.getOrElse(r.fileSize)}")))
    }

  /** A request for a file (a name with an extension, or anything under _next/) that isn't there. */
  def uiMissingFile(base: Path, segments: List[String]): Boolean =
    segments.nonEmpty &&
      (segments.head == "_next" || segments.last.contains('.')) &&
      !java.nio.file.Files.exists(base.resolve(segments.mkString("/")).normalize())

  /** The hashed assets (the web app's `/assets/`, Next's `/old/_next/static/`) never change : cached for good. The pages and route payloads keep their
    * names across builds : always revalidated (against their content ETag). The API answers set their own headers.
    */
  def uiCacheControlFor(path: String): Option[String] =
    if (path.startsWith("/api/") || path.startsWith("/docs")) None
    else if (path.startsWith("/assets/") || path.startsWith(s"/$classicPrefix/_next/static/")) Some("public, max-age=31536000, immutable")
    else Some("no-cache")

  /** Browsers kept the files served before `uiCacheControl` existed (no Cache-Control, dated 1970 : heuristically
    * fresh for years), the route payloads (`__next.*.txt?_rsc=...`, the same URLs from one build to the next) above
    * all, and used them without asking. Every browser gets its cache for the site cleared once, on its first page
    * load without this cookie ; bump the cookie's value to clear them all again.
    */
  val uiCacheResetCookie = "sotohp-ui-cache"
  val uiCacheResetValue  = "2026-12-13"

  val uiCacheControl: zio.http.HandlerAspect[Any, Unit] =
    zio.http.HandlerAspect.interceptHandlerStateful(
      zio.http.Handler.fromFunction[zio.http.Request] { request =>
        val cacheReset = !request.cookie(uiCacheResetCookie).exists(_.content == uiCacheResetValue)
        ((request.url.path.encode, cacheReset), (request, ()))
      }
    )(
      zio.http.Handler.fromFunction[((String, Boolean), zio.http.Response)] { case ((path, cacheReset), response) =>
        uiCacheControlFor(path) match {
          case Some(value) if response.status.isSuccess || response.status == zio.http.Status.NotModified =>
            // a page, 304 included (no content type then) : a route, not a file
            val page = !path.startsWith(s"/$classicPrefix/_next/") && (path.endsWith(".html") || !path.split('/').lastOption.exists(_.contains('.')))
            val withCacheControl = response.addHeader(zio.http.Header.Custom("Cache-Control", value))
            if (!(cacheReset && page)) withCacheControl
            else
              withCacheControl
                .addHeader(zio.http.Header.Custom("Clear-Site-Data", "\"cache\""))
                .addCookie(
                  zio.http.Cookie.Response(
                    uiCacheResetCookie,
                    uiCacheResetValue,
                    path = Some(zio.http.Path.root),
                    maxAge = Some(java.time.Duration.ofDays(3650)),
                    isSecure = false, // the plain http address of the home network too
                    isHttpOnly = true,
                    sameSite = Some(zio.http.Cookie.SameSite.Lax)
                  )
                )
          case _                                                                                          => response
        }
      }
    )

  def buildFrontRoutes: IO[Throwable, List[ZServerEndpoint[ApiEnv, Any]]] = for {
    dir       <- ApiConfig.config.map(_.clientResourcesPath)
    uiBaseDir <- ZIO
                   .attempt(
                     Path
                       .of(dir)
                       .toAbsolutePath
                       .normalize()
                       .toString
                   )
                   .logError("Issue with the user interface resources path")
    _         <- (ZIO.logInfo("User interface resources path") @@ LogContext.kv("uiBaseDir" -> uiBaseDir))
  } yield {
    htmlStaticAssets(uiBaseDir)
  }

  def server = for {
    _           <- ZIO.logInfo("Starting service")
    frontRoutes <- buildFrontRoutes
    _           <- ZIO.logInfo("Front routes are ready")
    allRoutes    = apiRoutes ++ apiDocRoutes ++ frontRoutes
    httpApp      = ZioHttpInterpreter().toHttp(allRoutes) @@ writeGate @@ uiCacheControl
    _           <- ZIO.logInfo("All routes are ready")
    _           <- syncStatusBroadcaster.forkDaemon
    zservice    <- Server.serve(httpApp)
  } yield zservice

  // The synchronize loop updates an in-memory counter on every file it looks at — far too often
  // to publish an SSE event per update (it would flood the bus for no benefit; checkedCount alone
  // can tick thousands of times a second on fast local storage). Instead, poll that counter from
  // here once a second while (and exactly one tick after) a run is active, and publish a single
  // "sync" event each time — the frontend already refetches the full status on that event, so
  // there's no payload to get right here, just the cadence. This turns the settings page from
  // "refreshes every 3s no matter what" into "updates about once a second, only while it matters".
  def syncStatusBroadcaster: ZIO[MediaService & EventBusService, Nothing, Unit] = {
    def loop(wasRunning: Boolean): ZIO[MediaService & EventBusService, Nothing, Unit] =
      for {
        _      <- ZIO.sleep(1.second)
        status <- MediaService.synchronizeStatus().orDie
        _      <- EventBusService.publish(ApiEvent("sync", None, ApiEventAction.updated)).when(status.running || wasRunning)
        _      <- loop(status.running)
      } yield ()
    loop(false)
  }

  val serverConfigLayer = ZLayer.fromZIO {
    for {
      config <- ApiConfig.config
      port    = config.listeningPort
      nif     = "0.0.0.0"
    } yield {
      Server.Config.default
        .binding(nif, port)
        .copy(
          responseCompression = None,
          soBacklog = 100,
          avoidContextSwitching = false,
          tcpNoDelay = true,
          keepAlive = true
        )
    }
  }

  def generateOpenApiSpec(fileName: String): Task[Unit] = {
    import sttp.tapir.docs.openapi.OpenAPIDocsInterpreter
    import sttp.apispec.openapi.circe._
    import io.circe.syntax._

    val info = Info(title = "SOTOHP API", version = "1.0", description = Some("Medias management software by @crodav"))
    val docs = OpenAPIDocsInterpreter().toOpenAPI(apiRoutes.map(_.endpoint), info)
    val json = docs.asJson.spaces2

    ZIO.attempt(Files.writeString(Path.of(fileName), json, StandardCharsets.UTF_8)).unit
  }

  val writeLockServiceLayer: ZLayer[Any, Throwable, WriteLockService] =
    ZLayer.fromZIO(ApiConfig.config.map(_.writeLock)) >>> WriteLockService.live

  val securityServiceLayer: ZLayer[Any, Nothing, SecurityService] =
    ZLayer
      .fromZIO {
        ApiConfig.config.map(_.auth).orDie
      }
      .flatMap { authConfigEnv =>
        val authConfig = authConfigEnv.get
        if (authConfig.enabled) {
          ZLayer.succeed(authConfig) >>> SecurityService.live
        } else {
          SecurityService.disabled
        }
      }

  override def run = {
    getArgs.flatMap { args =>
      args.toList match {
        case "--just-generate-openapi-specs" :: fileName :: Nil =>
          generateOpenApiSpec(fileName)
        case _                                                  =>
          for {
            config <- ApiConfig.config
            _      <- (ZIO.logInfo("Authentication configuration") @@ LogContext.kv("authEnabled" -> config.auth.enabled))
            _      <- server
                        .provide(
                          LMDB.live,
                          MediaService.live,
                          SearchService.live,
                          securityServiceLayer,
                          writeLockServiceLayer,
                          EventBusService.live,
                          ErahsSyncService.live,
                          OperationsRunner.live,
                          serverConfigLayer,
                          Server.live,
                          Scope.default
                        )
          } yield ()
      }
    }
  }
}
