package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{ClusteringParams, ClusteringProgress, FeaturesClustering, MediaService}
import zio.*
import zio.lmdb.LMDB

/** Groups the whole collection into clusters of visually similar photos and stores the assignments, see
  * `fr.janalyse.sotohp.service.FeaturesClustering` - also started on demand from the settings of the user interface.
  *
  * Args (all optional): `--radius=0.16` (max cosine distance between neighbours),
  * `--minPts=3` (neighbours, incl. self, to be a cluster core), `--neighbors=100`
  * (per-point candidate cap), `--ef=256` (HNSW search width).
  */
object MediaFeaturesClustering extends CommonsCLI {

  private def parse(args: Chunk[String]): ClusteringParams = {
    val defaults = FeaturesClustering.mediaDefaults
    def num(name: String, default: Double): Double =
      args.collectFirst { case s if s.startsWith(s"--$name=") => s.stripPrefix(s"--$name=") }.flatMap(_.toDoubleOption).getOrElse(default)
    ClusteringParams(
      radius = num("radius", defaults.radius),
      minPts = num("minPts", defaults.minPts).toInt.max(2),
      neighbors = num("neighbors", defaults.neighbors).toInt.max(8),
      ef = num("ef", defaults.ef).toInt.max(32)
    )
  }

  override def run =
    (for {
      args     <- getArgs
      params    = parse(args)
      _        <- Console.printLine(s"parameters: radius=${params.radius} minPts=${params.minPts} neighbors=${params.neighbors} ef=${params.ef}")
      progress <- Ref.make(ClusteringProgress())
      result   <- FeaturesClustering.clusterMedias(params, progress)
      _        <- Console.printLine(s"${result.clusterCount} clusters covering ${result.clusteredCount} photos, ${result.vectorCount - result.clusteredCount} left unclustered")
      _        <- Console.printLine("cluster assignments stored")
    } yield ())
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )
}
