package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.{FaceFeaturesProcessor, LocalAIFaceFeaturesProcessor}
import fr.janalyse.sotohp.processor.config.FaceFeaturesConfig
import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{FaceInference, MediaService}
import zio.*
import zio.lmdb.LMDB

/** Would the faces fltmia's detector misses be worth embedding anyway, aligned on their stored box by its landmark
  * model (fltmia's `fallback_box`) ? Measured on the big faces lacking a vector of the current model, nothing stored :
  *   - those a human has identified : the person face inference would give their fallback vector, against the one
  *     the human chose - right, wrong, or nobody (none of them is in the gallery, they have no vector)
  *   - those nobody has identified (nor ignored) : how many would be given a name at all
  *
  * Args (all optional) : `--sample=400` faces of each kind, `--seed=1`, `--parallelism=8`.
  */
object FaceFallbackEvaluate extends CommonsCLI {

  override def run =
    logic
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )

  private def argValue(args: Chunk[String], name: String): Option[String] =
    args.collectFirst { case arg if arg.startsWith(s"--$name=") => arg.stripPrefix(s"--$name=") }

  // As ComputeFaceFeatures : longest side of the box in pixels of the full resolution image turned by its EXIF
  // orientation, unknown dimensions counting as big enough.
  private def bigEnough(face: Face, original: Original, minFaceSize: Int): Boolean =
    original.dimension.forall { dimension =>
      val turned          = original.orientation.exists(o => Math.floorMod(o.rotationDegrees, 180) == 90)
      val (width, height) = if (turned) (dimension.height.value, dimension.width.value) else (dimension.width.value, dimension.height.value)
      math.max(face.box.width.value * width, face.box.height.value * height) >= minFaceSize
    }

  enum Outcome {
    case Right, Wrong, Nobody, NoVector, Failed
  }

  val logic =
    for {
      args          <- getArgs
      sampleSize     = argValue(args, "sample").flatMap(_.toIntOption).filter(_ > 0).getOrElse(400)
      seed           = argValue(args, "seed").flatMap(_.toLongOption).getOrElse(1L)
      parallelism    = argValue(args, "parallelism").flatMap(_.toIntOption).filter(_ > 0).getOrElse(8)
      minFaceSize   <- FaceFeaturesConfig.config.map(_.minFaceSize)
      processor     <- FaceFeaturesProcessor.allocate().flatMap {
                         case fltmia: LocalAIFaceFeaturesProcessor => ZIO.succeed(fltmia)
                         case _                                    => ZIO.fail(new IllegalStateException("the fltmia face features engine is needed"))
                       }
      profile       <- FaceInference.currentProfile()
      _             <- Console.printLine(s"profile: $profile")
      knownFaces    <- FaceInference.featuresForIdentifiedFaces()
      ignoredFaces  <- FaceInference.featuresForIgnoredFaces()
      knownFaceById  = knownFaces.map((face, _) => face.faceId -> face).toMap
      facesPerPerson = knownFaces.flatMap((face, _) => face.identifiedPersonId).groupBy(identity).map((personId, occurrences) => personId -> occurrences.size)
      _             <- Console.printLine(s"gallery: ${knownFaces.size} identified faces with a vector, ${facesPerPerson.size} people")
      lacking       <- MediaService
                         .faceList()
                         .filter(face => !face.inferredIgnore.contains(true))
                         .filterZIO(face => MediaService.faceFeaturesGetCurrent(face.faceId).map(_.isEmpty))
                         .mapZIO(face => MediaService.originalGet(face.originalId).map(_.map(original => (original, face))))
                         .collectSome
                         .filter((original, face) => bigEnough(face, original, minFaceSize))
                         .runCollect
      (identified, unidentified) = lacking.partition((_, face) => face.identifiedPersonId.isDefined)
      _             <- Console.printLine(s"big faces lacking a vector: ${identified.size} identified, ${unidentified.size} not (ignored ones left out)")
      random         = new scala.util.Random(seed)
      identifiedSet  = random.shuffle(identified.toVector).take(sampleSize)
      unidentifiedSet = random.shuffle(unidentified.toVector).take(sampleSize)
      results       <- FaceInference.withKnownFacesVectorIndex(knownFaces) { vectorIndex =>
                         def evaluate(original: Original, face: Face): UIO[(Face, Outcome, Option[Double])] =
                           (for {
                             image  <- ZIO.attemptBlocking {
                                         val loaded = BasicImaging.load(original.absoluteMediaPath)
                                         BasicImaging.rotate(loaded, original.orientation.map(_.rotationDegrees).getOrElse(0).toDouble)
                                       }
                             vector <- processor.embedFaceOnBox(face, image)
                             person <- ZIO.foreach(vector)(v =>
                                         FaceInference.bestCandidate(profile, vectorIndex, knownFaceById, ignoredFaces, facesPerPerson)(
                                           face,
                                           FaceFeatures(face.faceId, v, processor.modelTag)
                                         )
                                       )
                           } yield (vector, person.flatten.map(candidate => (candidate.id, candidate.dist)))).fold(
                             _ => (face, Outcome.Failed, None),
                             {
                               case (None, _)                                                       => (face, Outcome.NoVector, None)
                               case (Some(_), None)                                                 => (face, Outcome.Nobody, None)
                               case (Some(_), Some((person, distance))) if face.identifiedPersonId.contains(person) => (face, Outcome.Right, Some(distance))
                               case (Some(_), Some((_, distance)))                                  => (face, Outcome.Wrong, Some(distance))
                             }
                           )
                         for {
                           ofIdentified   <- ZIO.foreachPar(identifiedSet)(evaluate.tupled).withParallelism(parallelism)
                           ofUnidentified <- ZIO.foreachPar(unidentifiedSet)(evaluate.tupled).withParallelism(parallelism)
                         } yield (ofIdentified, ofUnidentified)
                       }
      (ofIdentified, ofUnidentified) = results
      count          = (results: Vector[(Face, Outcome, Option[Double])], outcome: Outcome) => results.count(_._2 == outcome)
      _             <- {
                         val n        = ofIdentified.size
                         val pct      = (k: Int, of: Int) => if (of == 0) "-" else f"${100.0 * k / of}%.1f%%"
                         val right    = count(ofIdentified, Outcome.Right)
                         val wrong    = count(ofIdentified, Outcome.Wrong)
                         val nobody   = count(ofIdentified, Outcome.Nobody)
                         val named    = right + wrong
                         val failed   = count(ofIdentified, Outcome.Failed) + count(ofIdentified, Outcome.NoVector)
                         val m        = ofUnidentified.size
                         val uNamed   = count(ofUnidentified, Outcome.Right) + count(ofUnidentified, Outcome.Wrong)
                         val uFailed  = count(ofUnidentified, Outcome.Failed) + count(ofUnidentified, Outcome.NoVector)
                         Console.printLine(s"identified faces, $n sampled : ${pct(right, n)} given their person, ${pct(wrong, n)} another one, ${pct(nobody, n)} nobody, $failed failed") *>
                           Console.printLine(s"  precision when named : ${pct(right, named)} ($right right, $wrong wrong)") *>
                           ZIO.foreachDiscard(List(0.20, 0.24, 0.28, 0.32)) { threshold =>
                             val r = ofIdentified.count((_, o, d) => o == Outcome.Right && d.exists(_ <= threshold))
                             val w = ofIdentified.count((_, o, d) => o == Outcome.Wrong && d.exists(_ <= threshold))
                             val u = ofUnidentified.count((_, o, d) => (o == Outcome.Right || o == Outcome.Wrong) && d.exists(_ <= threshold))
                             Console.printLine(f"  matched within $threshold%.2f : ${pct(r, n)} given their person, precision ${pct(r, r + w)} ($r right, $w wrong), unidentified named ${pct(u, m)}")
                           } *>
                           Console.printLine(s"unidentified faces, $m sampled : ${pct(uNamed, m)} would be given a name, $uFailed failed") *>
                           ZIO.foreachDiscard(ofIdentified.filter(_._2 == Outcome.Wrong).take(20))((face, _, distance) =>
                             Console.printLine(f"  wrong: ${face.faceId.asString} (distance ${distance.getOrElse(0d)}%.3f)")
                           )
                       }
    } yield ()
}
