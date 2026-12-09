package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{ClusteringParams, ClusteringProgress, FeaturesClustering, MediaService}
import fr.janalyse.sotohp.service.MediaServiceLive.given // `KeyCodec[OriginalId]` for the scratch index of `--radii`
import zio.*
import zio.lmdb.LMDB

/** Groups the whole collection into clusters of visually similar photos and stores the assignments, see
  * `fr.janalyse.sotohp.service.FeaturesClustering` - also started on demand from the settings of the user interface.
  *
  * Args (all optional): `--radius=0.16` (max cosine distance between neighbours),
  * `--minPts=3` (neighbours, incl. self, to be a cluster core), `--neighbors=100`
  * (per-point candidate cap), `--ef=256` (HNSW search width).
  *
  * `--radii=0.05,0.1,0.15` tunes the radius instead (after a change of model): the neighbourhoods are searched once,
  * up to the largest radius, and the clusters each radius would make are printed; nothing is stored.
  */
object MediaFeaturesClustering extends CommonsCLI {

  private def arg(args: Chunk[String], name: String): Option[String] =
    args.collectFirst { case s if s.startsWith(s"--$name=") => s.stripPrefix(s"--$name=") }

  private def parse(args: Chunk[String]): ClusteringParams = {
    val defaults = FeaturesClustering.mediaDefaults
    def num(name: String, default: Double): Double = arg(args, name).flatMap(_.toDoubleOption).getOrElse(default)
    ClusteringParams(
      radius = num("radius", defaults.radius),
      minPts = num("minPts", defaults.minPts).toInt.max(2),
      neighbors = num("neighbors", defaults.neighbors).toInt.max(8),
      ef = num("ef", defaults.ef).toInt.max(32)
    )
  }

  private def compareRadii(params: ClusteringParams, radii: List[Double]) =
    for {
      progress  <- Ref.make(ClusteringProgress())
      features  <- MediaService.mediaFeaturesList().runCollect
      vectors    = features.toVector.map(mf => mf.originalId -> mf.features)
      _         <- Console.printLine(s"${vectors.size} vectors, neighbourhoods searched up to ${radii.max}")
      neighbours <- FeaturesClustering.neighbourhoods("mediaFeaturesClusteringRadiiTmp", vectors, params, radii.max, progress)
      nearest    = neighbours.flatMap(_.iterator.map(_._2).filter(_ > 1e-6).minOption).sorted
      _         <- Console.printLine(s"nearest other photo within ${radii.max}: ${nearest.length} photos, distance quartiles " +
                     List(0.25, 0.5, 0.75).map(q => nearest.lift((nearest.length * q).toInt).fold("-")(d => f"$d%.3f")).mkString(" "))
      _         <- ZIO.foreachDiscard(radii.sorted) { radius =>
                     val labels = FeaturesClustering.labelsFor(neighbours, radius, params.minPts)
                     val sizes  = labels.iterator.filter(_ >= 0).toSeq.groupBy(identity).values.map(_.size).toVector.sorted.reverse
                     Console.printLine(
                       f"radius=$radius%.3f clusters=${sizes.size}%6d clustered=${sizes.sum}%7d (${100.0 * sizes.sum / vectors.size}%4.1f%%) " +
                         f"over 100=${sizes.count(_ > 100)}%4d largest=${sizes.take(5).mkString(",")}"
                     )
                   }
    } yield ()

  override def run =
    (for {
      args   <- getArgs
      params  = parse(args)
      radii   = arg(args, "radii").toList.flatMap(_.split(',').flatMap(_.trim.toDoubleOption))
      _      <- Console.printLine(s"parameters: radius=${params.radius} minPts=${params.minPts} neighbors=${params.neighbors} ef=${params.ef}")
      _      <- if (radii.nonEmpty) compareRadii(params, radii)
                else
                  for {
                    progress <- Ref.make(ClusteringProgress())
                    result   <- FeaturesClustering.clusterMedias(params, progress)
                    _        <- Console.printLine(s"${result.clusterCount} clusters covering ${result.clusteredCount} photos, ${result.vectorCount - result.clusteredCount} left unclustered")
                    _        <- Console.printLine("cluster assignments stored")
                  } yield ()
    } yield ())
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )
}
