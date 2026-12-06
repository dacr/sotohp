package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{ClusteringParams, ClusteringProgress, FaceClusteringQuality, FeaturesClustering, MediaService}
import fr.janalyse.sotohp.service.MediaServiceLive.given // brings `KeyCodec[FaceId]` into scope for the scratch vector index
import zio.*
import zio.lmdb.LMDB

/** Groups every detected face into clusters of visually similar faces and stores the assignments, see
  * `fr.janalyse.sotohp.service.FeaturesClustering` - also started on demand from the settings of the user interface.
  * Unlike identified persons (a human decision) this is purely unsupervised - a "you might want to name these"
  * grouping of faces nobody has labelled yet.
  *
  * Args (all optional): `--radius=` (max cosine distance between neighbours, defaults to the configured
  * model's `FaceMatchingProfile.clusteringRadius` - 0.16 for the historical model),
  * `--minPts=3` (neighbours, incl. self, to be a cluster core), `--neighbors=100`
  * (per-point candidate cap), `--ef=256` (HNSW search width), `--dry-run` (report only, store nothing),
  * `--radii=0.35,0.4,0.45` (compare several radii in one run : report only, nothing stored).
  *
  * Every run reports the clustering quality against the faces a human has confirmed : purity (different
  * people merged into one cluster lower it) and cohesion (one person split across clusters lowers it).
  */
object FaceFeaturesClustering extends CommonsCLI {

  case class Params(clustering: ClusteringParams, radii: Option[List[Double]], dryRun: Boolean)

  private def parse(args: Chunk[String], defaults: ClusteringParams): Params = {
    def num(name: String, default: Double): Double =
      args.collectFirst { case s if s.startsWith(s"--$name=") => s.stripPrefix(s"--$name=") }.flatMap(_.toDoubleOption).getOrElse(default)
    Params(
      clustering = ClusteringParams(
        radius = num("radius", defaults.radius),
        minPts = num("minPts", defaults.minPts).toInt.max(2),
        neighbors = num("neighbors", defaults.neighbors).toInt.max(8),
        ef = num("ef", defaults.ef).toInt.max(32)
      ),
      radii = args
        .collectFirst { case s if s.startsWith("--radii=") => s.stripPrefix("--radii=").split(",").toList.flatMap(_.trim.toDoubleOption) }
        .filter(_.nonEmpty),
      dryRun = args.contains("--dry-run")
    )
  }

  override def run =
    (for {
      args     <- getArgs
      model    <- MediaService.faceFeaturesModel()
      _        <- Console.printLine(s"face features model: ${model.getOrElse("historical DJL model")}")
      defaults <- FeaturesClustering.faceDefaults()
      _        <- logic(parse(args, defaults))
    } yield ())
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )

  private val header =
    f"${"radius"}%7s ${"clusters"}%9s ${"clustered"}%10s ${"largest"}%8s ${"purity"}%8s ${"cohesion"}%9s ${"confirmed clustered"}%20s"

  private val legend =
    "purity: share of clustered confirmed faces whose cluster's majority is their own person (low = different people merged)\n" +
      "cohesion: share of a person's clustered confirmed faces sitting in that person's main cluster (low = people split up)"

  def logic(params: Params) = {
    val p = params.clustering
    params.radii match {
      // one radius, stored unless dry run : the very operation of the settings
      case None if !params.dryRun =>
        for {
          _        <- Console.printLine(s"parameters: radius=${p.radius} minPts=${p.minPts} neighbors=${p.neighbors} ef=${p.ef}")
          progress <- Ref.make(ClusteringProgress())
          result   <- FeaturesClustering.clusterFaces(p, progress)
          _        <- Console.printLine(
                        f"${result.clusterCount} clusters covering ${result.clusteredCount} faces (largest ${result.largestCluster}), " +
                          f"purity ${result.purity.getOrElse(0d) * 100}%.2f%%, cohesion ${result.cohesion.getOrElse(0d) * 100}%.2f%%"
                      )
          _        <- Console.printLine("face cluster assignments stored")
        } yield ()
      // compare radii, nothing stored
      case radiiOption            =>
        val radii = radiiOption.getOrElse(List(p.radius)).sorted
        ZIO.logSpan("Cluster faces by feature vectors") {
          for {
            _                    <- Console.printLine(s"parameters: radius=${radii.mkString(",")} minPts=${p.minPts} neighbors=${p.neighbors} ef=${p.ef} (nothing stored)")
            (vectors, confirmed) <- FeaturesClustering.loadFaces()
            progress             <- Ref.make(ClusteringProgress())
            neighbours           <- FeaturesClustering.neighbourhoods(FeaturesClustering.faceIndexCollectionName, vectors, p, radii.last, progress)
            faceIds               = vectors.map(_._1)
            _                    <- Console.printLine(header)
            _                    <- ZIO.foreachDiscard(radii) { radius =>
                                      val quality = FeaturesClustering.faceQuality(faceIds, FeaturesClustering.labelsFor(neighbours, radius, p.minPts), confirmed)
                                      Console.printLine(qualityRow(radius, quality))
                                    }
            _                    <- Console.printLine(legend)
          } yield ()
        }
    }
  }

  private def qualityRow(radius: Double, q: FaceClusteringQuality): String =
    f"$radius%7.3f ${q.clusterCount}%9d ${q.clusteredCount}%10d ${q.largestCluster}%8d ${q.purity * 100}%7.2f%% ${q.cohesion * 100}%8.2f%% ${s"${q.confirmedClustered}/${q.confirmedCount}"}%20s"
}
