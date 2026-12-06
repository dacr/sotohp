package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{FaceInferenceProgress, MediaService, FaceInference as Inference}
import zio.*
import zio.lmdb.LMDB

/** Infers who unconfirmed faces are, see `fr.janalyse.sotohp.service.FaceInference` - also started on demand from the
  * settings of the user interface. The matching profile values can be overridden from the command line, see
  * `FaceMatchingProfile.withOverrides`.
  */
object FaceInference extends CommonsCLI {

  override def run =
    (for {
      args     <- getArgs
      model    <- MediaService.faceFeaturesModel()
      profile  <- Inference.currentProfile().map(_.withOverrides(args))
      _        <- Console.printLine(s"face features model: ${model.getOrElse("historical DJL model")} - matching profile: $profile")
      progress <- Ref.make(FaceInferenceProgress())
      result   <- Inference.run(profile, progress)
      _        <- Console.printLine(s"${result.knownCount} identified and confirmed faces")
      _        <- Console.printLine(s"${result.ignoredCount} ignored faces (used to veto inference)")
      _        <- Console.printLine(s"${result.unknownCount} unknown faces with ${result.alreadyInferredCount} inferred and unconfirmed")
      _        <- Console.printLine(s"${result.newlyInferredCount} new faces inferred")
      _        <- Console.printLine(s"${result.clearedCount} stale inferences cleared (faces this run could not evaluate: no vector from the current model, or too small)")
    } yield ())
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )
}
