package fr.janalyse.sotohp.service.model

import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.dao.*
import zio.lmdb.keycodecs.geo.GEOTools
import zio.lmdb.{LMDBCollection, LMDBIndex, LMDBMulti}

import java.time.Instant

case class MediaServiceDatabase(
  originalIdByTimestamp: LMDBIndex[(Instant, OriginalId), OriginalId],
  originalIdByPosition: LMDBIndex[Long, OriginalId],
  originalIdByBagId: LMDBIndex[BagId, (Instant, OriginalId)],
  faceIdByPersonId: LMDBIndex[PersonId, (Instant, FaceId)],
  originalIdByStoreId: LMDBIndex[StoreId, OriginalId],
  originalIdByLocation: LMDBIndex[GEOTools.Location, OriginalId],
  originalIdByClusterId: LMDBIndex[Int, OriginalId],
  faceIdByClusterId: LMDBIndex[Int, FaceId],

  originals: LMDBCollection[OriginalId, DaoOriginal],
  states: LMDBCollection[OriginalId, DaoState],
  bags: LMDBCollection[BagId, DaoBag],
  medias: LMDBCollection[OriginalId, DaoMedia],
  owners: LMDBCollection[OwnerId, DaoOwner],
  stores: LMDBCollection[StoreId, DaoStore],
  keywordRules: LMDBCollection[StoreId, DaoKeywordRules],
  classifications: LMDBCollection[OriginalId, DaoOriginalClassifications],
  detectedFaces: LMDBCollection[FaceId, DaoDetectedFace],
  originalFaces: LMDBCollection[OriginalId, DaoOriginalFaces],
  faceFeatures: LMDBCollection[FaceId, DaoFaceFeatures],
  originalFaceFeatures: LMDBCollection[OriginalId, DaoOriginalFaceFeatures],
  mediaFeatures: LMDBCollection[OriginalId, DaoMediaFeatures],
  originalMediaFeatures: LMDBCollection[OriginalId, DaoOriginalMediaFeatures],
  mediaClusters: LMDBCollection[OriginalId, DaoMediaCluster],
  faceClusters: LMDBCollection[FaceId, DaoFaceCluster],
  captions: LMDBCollection[OriginalId, DaoOriginalCaption],
  objects: LMDBCollection[OriginalId, DaoOriginalDetectedObjects],
  miniatures: LMDBCollection[OriginalId, DaoOriginalMiniatures],
  normalized: LMDBCollection[OriginalId, DaoOriginalNormalized],
  persons: LMDBCollection[PersonId, DaoPerson],
  portfolios: LMDBCollection[PortfolioId, DaoPortfolio],
  portfolioAssets: LMDBMulti[PortfolioId, DaoAsset],
  originalAliases: LMDBCollection[OriginalId, DaoOriginalAlias]
)
