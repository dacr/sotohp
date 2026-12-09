package fr.janalyse.sotohp.service

import fr.janalyse.sotohp.core.LogContext
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.MediaServiceLive.given // brings `KeyCodec[OriginalId]`/`KeyCodec[FaceId]` into scope for `LMDBVectorIndex.create`
import zio.*
import zio.lmdb.LMDB
import zio.lmdb.keycodecs.KeyCodec
import zio.lmdb.vector.{HnswParams, LMDBVectorIndex, VectorMetric}

/** What a clustering run is busy with : loading the vectors, building their approximate index, searching the
  * neighbourhood of every vector, then grouping and storing.
  */
enum ClusteringPhase {
  case Loading, Indexing, Searching, Storing, Done
}

/** Where a clustering run is, updated as it goes. `purity`/`cohesion` : faces only, see `FaceClusteringQuality`. */
case class ClusteringProgress(
  phase: ClusteringPhase = ClusteringPhase.Loading,
  radius: Double = 0d,
  vectorCount: Int = 0,
  searchedCount: Long = 0,
  clusterCount: Int = 0,
  clusteredCount: Int = 0,
  largestCluster: Int = 0,
  purity: Option[Double] = None,
  cohesion: Option[Double] = None
)

/** DBSCAN parameters.
  * @param radius    max cosine distance between neighbours
  * @param minPts    neighbours, incl. self, to be a cluster core
  * @param neighbors per-point candidate cap
  * @param ef        HNSW search width
  */
case class ClusteringParams(radius: Double, minPts: Int = 3, neighbors: Int = 100, ef: Int = 256)

/** Clustering quality, measured against the faces a human has confirmed.
  * @param purity    share of clustered confirmed faces whose cluster's majority is their own person (low = different people merged)
  * @param cohesion  share of a person's clustered confirmed faces sitting in that person's main cluster (low = people split up)
  */
case class FaceClusteringQuality(clusterCount: Int, clusteredCount: Int, largestCluster: Int, purity: Double, cohesion: Double, confirmedClustered: Int, confirmedCount: Int)

/** Groups vectors into clusters of visually similar photos (whole-image vectors) or faces (face vectors of the current
  * model), and stores the assignments (`MediaService.mediaClusterList`/`faceClusterList`, `/api/.../clusters`).
  * Shared by the `MediaFeaturesClustering`/`FaceFeaturesClustering` CLIs and the API (settings, on demand).
  *
  * DBSCAN over the stored feature vectors: no `k` to pick, and vectors with no near neighbour are left unclustered
  * ("noise", clusterId `-1`) rather than forced into a group. The epsilon-neighbourhoods are answered by an
  * approximate (HNSW) index - the same `zio-lmdb-vector` machinery `FaceInference` uses - so the whole thing is
  * O(n * k), not O(n^2).
  */
object FeaturesClustering {

  /** The default photo clustering parameters, tuned for `qwen3-vl-embedding-2b` vectors (`--radii`, 2026-12-09): from
    * 0.08 up, chains of similar photos merge into clusters of thousands (0.16, the ResNet-18 radius, makes one of 34000).
    */
  val mediaDefaults: ClusteringParams = ClusteringParams(radius = 0.07)

  /** The default face clustering parameters, the radius from the matching profile of the current face model. */
  def faceDefaults(): ZIO[MediaService, Exception, ClusteringParams] =
    FaceInference.currentProfile().map(profile => ClusteringParams(radius = profile.clusteringRadius))

  // Precompute every point's epsilon-neighbourhood as index lists, then run textbook DBSCAN
  // over them. `neighborsOf(i)` already includes `i` itself (the index returns it at distance ~0).
  def dbscan(neighborsOf: Array[Array[Int]], minPts: Int): Array[Int] = {
    val n         = neighborsOf.length
    val labels    = Array.fill(n)(-2) // -2 = unvisited, -1 = noise, >=0 = cluster id
    var clusterId = 0
    var i         = 0
    while (i < n) {
      if (labels(i) == -2) {
        val seeds = neighborsOf(i)
        if (seeds.length < minPts) {
          labels(i) = -1 // provisional noise; may be claimed as a border point below
        } else {
          labels(i) = clusterId
          val queue = scala.collection.mutable.Queue.from(seeds.iterator.filter(_ != i))
          while (queue.nonEmpty) {
            val j = queue.dequeue()
            if (labels(j) == -1) labels(j) = clusterId // border point
            if (labels(j) == -2) {
              labels(j) = clusterId
              val jn = neighborsOf(j)
              if (jn.length >= minPts) jn.foreach(queue.enqueue)
            }
          }
          clusterId += 1
        }
      }
      i += 1
    }
    labels
  }

  /** Every neighbour of every vector within `maxRadius`, with its distance, as indexes into `vectors` : a smaller
    * radius only filters these. Through a scratch approximate index, dropped once done.
    */
  def neighbourhoods[K: KeyCodec](
    collectionName: String,
    vectors: Vector[(K, Array[Float])],
    params: ClusteringParams,
    maxRadius: Double,
    progress: Ref[ClusteringProgress]
  ): ZIO[LMDB, Nothing, Array[Array[(Int, Double)]]] = {
    val dimension = vectors.head._2.length
    val indexById = vectors.map(_._1).zipWithIndex.toMap
    ZIO.acquireReleaseWith(
      LMDB.collectionDrop(collectionName).ignore *>
        LMDBVectorIndex
          .create[K](collectionName, dimension, VectorMetric.Cosine, failIfExists = false)
          .orDieWith(err => new RuntimeException(err.toString))
    )(index => LMDB.collectionDrop(index.collection.name).orDieWith(err => new RuntimeException(err.toString))) { index =>
      for {
        _             <- progress.update(_.copy(phase = ClusteringPhase.Indexing))
        _             <- ZIO
                           .foreachDiscard(vectors)((id, features) => index.insert(id, features))
                           .orDieWith(err => new RuntimeException(err.toString))
        _             <- index
                           .buildApproximateIndex(HnswParams(m = 16, efConstruction = 100, efSearch = 64))
                           .orDieWith(err => new RuntimeException(err.toString))
                           .timed
                           .flatMap((elapsed, _) => (ZIO.logInfo("Approximate (HNSW) index built") @@ LogContext.kv("elapsedSeconds" -> elapsed.toSeconds)))
        _             <- progress.update(_.copy(phase = ClusteringPhase.Searching))
        neighborLists <- ZIO
                           .foreachPar(vectors) { (id, features) =>
                             index
                               .searchApproximate(features, k = params.neighbors, ef = Some(params.ef))
                               .orDieWith(err => new RuntimeException(err.toString))
                               .map(hits => indexById(id) -> hits.collect { case (other, dist) if dist <= maxRadius => (indexById(other), dist) }.toArray)
                               .tap(_ => progress.update(p => p.copy(searchedCount = p.searchedCount + 1)))
                           }
                           .withParallelism(java.lang.Runtime.getRuntime.availableProcessors())
      } yield {
        val arr = Array.fill(vectors.size)(Array.empty[(Int, Double)])
        neighborLists.foreach((i, ns) => arr(i) = ns)
        arr
      }
    }
  }

  def labelsFor(neighbours: Array[Array[(Int, Double)]], radius: Double, minPts: Int): Array[Int] =
    dbscan(neighbours.map(_.collect { case (j, dist) if dist <= radius => j }), minPts)

  private def withCounts(progress: ClusteringProgress, labels: Array[Int]): ClusteringProgress = {
    val sizes = labels.iterator.filter(_ >= 0).toSeq.groupBy(identity).view.mapValues(_.size).toMap
    progress.copy(clusterCount = sizes.size, clusteredCount = labels.count(_ >= 0), largestCluster = sizes.values.maxOption.getOrElse(0))
  }

  // -------------------------------------------------------------------------------------------------------------------
  /** Clusters every photo by its whole-image feature vector and stores the assignments. */
  def clusterMedias(params: ClusteringParams, progress: Ref[ClusteringProgress]): ZIO[MediaService & LMDB, Exception, ClusteringProgress] =
    OperationJournal.journaled(OperationJournal.MediaClusteringId)(clusterMediasLogic(params, progress))

  private def clusterMediasLogic(params: ClusteringParams, progress: Ref[ClusteringProgress]): ZIO[MediaService & LMDB, Exception, ClusteringProgress] =
    ZIO.logSpan("Cluster photos by whole-image feature vectors") {
      for {
        _          <- progress.set(ClusteringProgress(radius = params.radius))
        features   <- MediaService.mediaFeaturesList().runCollect
        _          <- (ZIO.logInfo("Feature vectors loaded") @@ LogContext.kv("count" -> features.size))
        _          <- ZIO.fail(new RuntimeException("no photo feature vectors - run ComputeMediaFeatures first")).when(features.isEmpty)
        vectors     = features.toVector.map(mf => mf.originalId -> mf.features)
        _          <- progress.update(_.copy(vectorCount = vectors.size))
        neighbours <- neighbourhoods("mediaFeaturesClusteringVectorIndexTmp", vectors, params, params.radius, progress)
        labels      = labelsFor(neighbours, params.radius, params.minPts)
        _          <- progress.update(p => withCounts(p, labels).copy(phase = ClusteringPhase.Storing))
        _          <- MediaService.mediaClustersReplace(vectors.map(_._1).zip(labels))
        finished   <- progress.updateAndGet(_.copy(phase = ClusteringPhase.Done))
      } yield finished
    }

  /** The face vectors of the current model, and the person of every confirmed face. */
  def loadFaces(): ZIO[MediaService, Exception, (Vector[(FaceId, Array[Float])], Map[FaceId, PersonId])] =
    for {
      features  <- MediaService.faceFeaturesListCurrent().runCollect
      confirmed <- MediaService.faceList().filter(_.identifiedPersonId.isDefined).runCollect.map(_.map(face => face.faceId -> face.identifiedPersonId.get).toMap)
      _         <- (ZIO.logInfo("Face feature vectors loaded") @@ LogContext.kv("count" -> features.size))
      _         <- ZIO.fail(new RuntimeException("no face feature vectors computed by the configured model - run make run-compute-face-features first")).when(features.isEmpty)
    } yield (features.toVector.map(ff => ff.faceId -> ff.features), confirmed)

  val faceIndexCollectionName = "faceFeaturesClusteringVectorIndexTmp"

  /** Clusters every face by its vector of the current model and stores the assignments. */
  def clusterFaces(params: ClusteringParams, progress: Ref[ClusteringProgress]): ZIO[MediaService & LMDB, Exception, ClusteringProgress] =
    OperationJournal.journaled(OperationJournal.FaceClusteringId)(clusterFacesLogic(params, progress))

  private def clusterFacesLogic(params: ClusteringParams, progress: Ref[ClusteringProgress]): ZIO[MediaService & LMDB, Exception, ClusteringProgress] =
    ZIO.logSpan("Cluster faces by feature vectors") {
      for {
        _                   <- progress.set(ClusteringProgress(radius = params.radius))
        (vectors, confirmed) <- loadFaces()
        _                   <- progress.update(_.copy(vectorCount = vectors.size))
        neighbours          <- neighbourhoods(faceIndexCollectionName, vectors, params, params.radius, progress)
        faceIds              = vectors.map(_._1)
        labels               = labelsFor(neighbours, params.radius, params.minPts)
        quality              = faceQuality(faceIds, labels, confirmed)
        _                   <- progress.update(p => withCounts(p, labels).copy(phase = ClusteringPhase.Storing, purity = Some(quality.purity), cohesion = Some(quality.cohesion)))
        _                   <- MediaService.faceClustersReplace(faceIds.zip(labels))
        finished            <- progress.updateAndGet(_.copy(phase = ClusteringPhase.Done))
      } yield finished
    }

  /** Clustering quality, measured against the faces a human has confirmed. */
  def faceQuality(faceIds: Vector[FaceId], labels: Array[Int], confirmed: Map[FaceId, PersonId]): FaceClusteringQuality = {
    val clusterSizes = labels.iterator.filter(_ >= 0).toSeq.groupBy(identity).view.mapValues(_.size).toMap
    // (cluster, person) of every confirmed face that got a cluster
    val labelled     = faceIds.indices.flatMap(i => confirmed.get(faceIds(i)).map(person => (labels(i), person)))
    val inClusters   = labelled.filter(_._1 >= 0)
    val purity       = inClusters.groupBy(_._1).values.map(members => members.groupBy(_._2).values.map(_.size).max).sum.toDouble / math.max(1, inClusters.size)
    val cohesion     = inClusters.groupBy(_._2).values.map(members => members.groupBy(_._1).values.map(_.size).max).sum.toDouble / math.max(1, inClusters.size)
    FaceClusteringQuality(clusterSizes.size, labels.count(_ >= 0), clusterSizes.values.maxOption.getOrElse(0), purity, cohesion, inClusters.size, labelled.size)
  }
}
