package fr.janalyse.sotohp.service

import fr.janalyse.sotohp.core.LogContext
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.service.MediaServiceLive.given // brings `KeyCodec[FaceId]` into scope, needed by `LMDBVectorIndex.create[FaceId]`
import zio.*
import zio.lmdb.LMDB
import zio.lmdb.vector.{HnswParams, LMDBVectorIndex, VectorMetric}

/** What a face inference run is busy with : loading the faces and their vectors, building the index of the
  * confirmed faces, matching every unconfirmed face against it, then clearing the guesses nothing supports anymore.
  */
enum FaceInferencePhase {
  case Loading, Indexing, Matching, Clearing, Done
}

/** Where a face inference run is, updated as it goes : read it from another fiber to follow the run. */
case class FaceInferenceProgress(
  phase: FaceInferencePhase = FaceInferencePhase.Loading,
  profile: Option[String] = None,
  knownCount: Int = 0,         // identified and confirmed faces : the gallery the others are matched against
  ignoredCount: Int = 0,       // faces marked as ignored, they veto inference on faces too near them
  unknownCount: Int = 0,       // unconfirmed faces having a vector of the current model, big enough
  alreadyInferredCount: Int = 0,
  toCheckCount: Int = 0,       // the unknown ones not marked as ignored : the work of the matching phase
  checkedCount: Long = 0,
  newlyInferredCount: Long = 0, // faces with no name before which got one
  clearedCount: Int = 0        // stale guesses cleared
)

/** Infers who unconfirmed faces are from the faces a human has already identified, using the face vectors of the
  * current embedding model. Shared by the `FaceInference` CLI and the API (settings, on demand).
  *
  * Safe while the API serves users : every face is read again just before being written, only its inferred fields
  * are changed, and a face confirmed or ignored meanwhile is left alone.
  */
object FaceInference {

  // do not process very low resolution faces
  val minimumFaceSize = 64d

  // The distances below (maximum match distance, runner-up margin, ignored-face veto, bootstrap values) live in
  // `FaceMatchingProfile`, one set per embedding model, since a distance only means something within one model's
  // space. For the historical DJL model (`FaceMatchingProfile.legacy`) they come from `FaceInferenceEvaluate`, which
  // scores a rule against the faces a human has already confirmed. Against the previous setting (0.16, plus "the two
  // closest faces must name the same person"), 0.20 with a 0.06 runner-up margin won on every axis it measured:
  // 99.76% vs 98.73% precision on people who are in the library, 76% vs 68% of them identified at all, and - the
  // measurement that matters most for a threshold this loose - 2.36% vs 5.08% of faces belonging to someone *not* in
  // the library wrongly given a name. Raising the threshold alone would have tripled that last number; it is the
  // runner-up margin that pays for the extra reach. Lowering the margin to 0.04 trades some of the safety back for
  // reach (82% identified, 4.76% of strangers misnamed).
  //
  // Any of them can be overridden from the command line, see `FaceMatchingProfile.withOverrides`.

  // A person is scored by the mean distance of their closest few faces rather than by their single closest one, so one
  // unusually flattering photo can't win on its own.
  val facesPerPersonConsidered = 3

  // A person with this few confirmed faces gets none of that averaging - the "mean of 3" collapses to "distance to
  // whichever 1-2 faces they have", so a single so-so photo can keep them out even when they really are the match.
  // `FaceInferenceEvaluate` measured what happens if such a "bootstrapping" person is judged by a looser threshold and
  // margin instead: recall for people with exactly 2 confirmed faces nearly doubled (25% -> 43%, still 100% precision
  // on that slice), while the stranger false-positive rate barely moved (2.51% -> 2.55% over 5374 held-out faces) and
  // every better-established bucket was untouched - only the *winning* candidate's own face count ever selects these
  // looser numbers, so someone with plenty of confirmed faces is scored exactly as before whether they win outright
  // or merely out-margin a bootstrapping runner-up. A person with a single confirmed face is a separate, structurally
  // unfixable case: with nothing else of them left to compare against, no threshold can recover a match - this only
  // helps once a person has a second confirmed photo to lean on. (The measured values above are the legacy profile's
  // 0.32 / 0.03, the looser threshold/margin themselves live in `FaceMatchingProfile`.)
  val bootstrapMaxFaces = 2

  // Wide enough that several *people* show up among the candidates - a person with thousands of enrolled faces would
  // otherwise fill the whole list and leave no runner-up to compare against. `ef` matches what the evaluation used, so
  // the numbers above are the ones this actually delivers.
  val nearestCandidatesToConsider = 50
  val candidateSearchEf           = 256

  // How many unknown faces are matched against the index concurrently.
  val searchParallelism = java.lang.Runtime.getRuntime.availableProcessors()

  /** The matching profile of the embedding model currently in use. */
  def currentProfile(): ZIO[MediaService, Exception, FaceMatchingProfile] =
    MediaService.faceFeaturesModel().map(FaceMatchingProfile.forModel)

  // -------------------------------------------------------------------------------------------------------------------
  def featuresForIdentifiedFaces(): ZIO[MediaService, Exception, Chunk[(Face, FaceFeatures)]] = {
    for {
      identifiedFaces <- MediaService.faceList().filter(_.identifiedPersonId.isDefined).runCollect
      featureByFace   <- ZIO.foreach(identifiedFaces) { detectedFace =>
                           MediaService
                             .faceFeaturesGetCurrent(detectedFace.faceId)
                             .map(feature => feature.map(detectedFace -> _))
                         }
    } yield featureByFace.flatten
  }

  def featuresForUnknowFaces(): ZIO[MediaService, Exception, Chunk[(Face, FaceFeatures)]] = {
    for {
      identifiedFaces <- MediaService.faceList().filter(_.identifiedPersonId.isEmpty).runCollect
      featureByFace   <- ZIO.foreach(identifiedFaces) { detectedFace =>
                           for {
                             original  <- MediaService.originalGet(detectedFace.originalId)
                             dimension  = original.flatMap(_.dimension)
                             faceWidth  = dimension.map(_.width.value * detectedFace.box.width.value)
                             faceHeight = dimension.map(_.height.value * detectedFace.box.height.value)
                             enoughBig  = dimension.isEmpty || (
                                            (faceWidth.getOrElse(0d) != 0d && faceHeight.getOrElse(0d) != 0d) &&
                                              (faceWidth.getOrElse(0d) >= minimumFaceSize || faceHeight.getOrElse(0d) >= minimumFaceSize)
                                          )
                             tuple     <- MediaService
                                            .faceFeaturesGetCurrent(detectedFace.faceId)
                                            .map(feature => feature.map(detectedFace -> _))
                           } yield tuple.filter(_ => enoughBig)
                         }
    } yield featureByFace.flatten
  }

  // Faces explicitly marked as ignored by the user. Their features are used to veto inference:
  // an unidentified face too near an ignored one gets no inferred person.
  def featuresForIgnoredFaces(): ZIO[MediaService, Exception, Chunk[(Face, FaceFeatures)]] = {
    for {
      ignoredFaces  <- MediaService.faceList().filter(_.inferredIgnore.contains(true)).runCollect
      featureByFace <- ZIO.foreach(ignoredFaces) { detectedFace =>
                         MediaService
                           .faceFeaturesGetCurrent(detectedFace.faceId)
                           .map(feature => feature.map(detectedFace -> _))
                       }
    } yield featureByFace.flatten
  }

  def mean(values: Iterable[Double]): Double = if (values.isEmpty) Double.MaxValue else values.sum / values.size

  // A face is "too near an ignored face" when its features are within the match distance of any ignored face.
  // Only ~900 entries in practice, so a plain scan stays cheap - not worth indexing.
  def isNearIgnoredFace(profile: FaceMatchingProfile, ignoredFaces: Chunk[(Face, FaceFeatures)])(face: Face, faceFeatures: FaceFeatures): Boolean = {
    ignoredFaces.exists { (ignoredFace, ignoredFeatures) =>
      ignoredFace.faceId != face.faceId && VectorMetric.Cosine.distance(faceFeatures.features, ignoredFeatures.features) <= profile.maxIgnoredMatchDistance
    }
  }

  /** The person `face` would be given, and its distance to them, by the rule [[identifyFaceWithConsensus]] applies ;
    * stores nothing.
    */
  def bestCandidate(profile: FaceMatchingProfile, vectorIndex: LMDBVectorIndex[FaceId], knownFaceById: Map[FaceId, Face], ignoredFaces: Chunk[(Face, FaceFeatures)], facesPerPerson: Map[PersonId, Int])(
    face: Face,
    faceFeatures: FaceFeatures
  ): UIO[Option[(id: PersonId, dist: Double)]] = {
    for {
      nearest                                            <- vectorIndex.searchApproximate(faceFeatures.features, k = nearestCandidatesToConsider, ef = Some(candidateSearchEf)).orDieWith(err => new RuntimeException(err.toString))
      // Score each *person* among the candidates rather than each face: whoever owns the closest faces overall, not
      // whoever happens to own the single closest one. That keeps someone with thousands of enrolled photos from
      // crowding everybody else out of the shortlist purely by weight of numbers.
      rankedPersons                                       = nearest
                                                              .flatMap((faceId, distance) => knownFaceById.get(faceId).flatMap(_.identifiedPersonId).map(personId => personId -> distance))
                                                              .groupBy((personId, _) => personId)
                                                              .toVector
                                                              .map((personId, theirs) => personId -> mean(theirs.map((_, distance) => distance).sorted.take(facesPerPersonConsidered)))
                                                              .sortBy((_, distance) => distance)

      bestCandidate: Option[(id: PersonId, dist: Double)] = {
        // veto inference when the face is too near a face the user marked as ignored
        if (isNearIgnoredFace(profile, ignoredFaces)(face, faceFeatures)) None
        else
          rankedPersons.headOption.flatMap { (bestPerson, bestDistance) =>
            // A person too new to have built up `facesPerPersonConsidered` confirmed faces gets no benefit from the
            // averaging above - `bestDistance` is really just "distance to their one or two photos" - so they're
            // judged by a looser threshold/margin instead of the production one, to bootstrap them once they're
            // clearly the best match. Only the *winner*'s own face count decides this: a well-established person's
            // numbers are unaffected whether they win outright or merely out-margin a bootstrapping runner-up.
            val bootstrapping    = facesPerPerson.getOrElse(bestPerson, Int.MaxValue) <= bootstrapMaxFaces
            val effectiveMax     = if (bootstrapping) profile.bootstrapMaxMatchDistance else profile.maxMatchDistance
            val effectiveMargin  = if (bootstrapping) profile.bootstrapMinRunnerUpMargin else profile.minRunnerUpMargin
            // Only identify when the runner-up person is clearly further away. Without that gap the face is ambiguous,
            // and abstaining beats guessing - this is what keeps faces of people who aren't in the library at all from
            // being handed a name.
            val runnerUpDistance = rankedPersons.drop(1).headOption.map((_, distance) => distance).getOrElse(Double.MaxValue)
            Option.when(bestDistance <= effectiveMax && (runnerUpDistance - bestDistance) >= effectiveMargin)(bestPerson -> bestDistance)
          }
      }
    } yield bestCandidate
  }

  def identifyFaceWithConsensus(profile: FaceMatchingProfile, vectorIndex: LMDBVectorIndex[FaceId], knownFaceById: Map[FaceId, Face], ignoredFaces: Chunk[(Face, FaceFeatures)], facesPerPerson: Map[PersonId, Int])(
    face: Face,
    faceFeatures: FaceFeatures
  ): ZIO[MediaService, Exception, Boolean] = {
    for {
      bestCandidate    <- FaceInference.bestCandidate(profile, vectorIndex, knownFaceById, ignoredFaces, facesPerPerson)(face, faceFeatures)

      now              <- Clock.currentDateTime
      inferredPersonId  = bestCandidate.map(_.id)
      // Read again : the user may have confirmed or ignored this face since it was loaded, and only the inferred fields
      // of what is stored now may change.
      current          <- MediaService.faceGet(face.faceId).map(_.filter(f => f.identifiedPersonId.isEmpty && !f.inferredIgnore.contains(true)))
      freshlyIdentified = current.exists { stored =>
                            inferredPersonId.isDefined && stored.inferredIdentifiedPersonId.isEmpty
                          }
      _                <- ZIO.foreachDiscard(current.filter(_.inferredIdentifiedPersonId != inferredPersonId)) { stored =>
                            val inferredTimestamp = inferredPersonId.map(_ => now)
                            MediaService.faceUpdate(
                              stored.faceId,
                              stored.copy(
                                inferredIdentifiedPersonId = inferredPersonId,
                                inferredIdentifiedPersonConfidence = bestCandidate.map(1d - _.dist),
                                inferredTimestamp = inferredTimestamp
                              )
                            )
                          }
    } yield freshlyIdentified
  }

  // A scratch vector index rebuilt from the current `knownFaces` on every run (mirrors how `knownFaces` itself is
  // always freshly recomputed) - dropped again once the run is done, so it doesn't linger as clutter in the database.
  private val vectorIndexCollectionName = "faceInferenceKnownFacesVectorIndexTmp"

  def withKnownFacesVectorIndex[R, E >: VectorIndexAcquireFailure, A](knownFaces: Chunk[(Face, FaceFeatures)])(use: LMDBVectorIndex[FaceId] => ZIO[R, E, A]): ZIO[R & LMDB, E, A] = {
    val dimension = knownFaces.headOption.map((_, features) => features.features.length).getOrElse(512)
    ZIO.acquireReleaseWith(
      LMDB.collectionDrop(vectorIndexCollectionName).ignore *>
        LMDBVectorIndex
          .create[FaceId](vectorIndexCollectionName, dimension, VectorMetric.Cosine, failIfExists = false)
          .mapError(err => VectorIndexAcquireFailure(err.toString))
          .tap(index =>
            ZIO
              .foreachDiscard(knownFaces) { (face, features) => index.insert(face.faceId, features.features) }
              .orDieWith(err => new RuntimeException(err.toString))
              .timed
              .flatMap((elapsed, _) => (ZIO.logInfo("Vector index loaded") @@ LogContext.kv("knownFacesCount" -> knownFaces.size, "elapsedSeconds" -> elapsed.toSeconds)))
          )
          // the matching runs one search per unknown face against this same, now-static set of known faces - far more
          // searches than there are vectors - so an approximate index pays for its build many times over.
          .tap(index =>
            index
              .buildApproximateIndex(HnswParams(m = 16, efConstruction = 100, efSearch = 64))
              .orDieWith(err => new RuntimeException(err.toString))
              .timed
              .flatMap((elapsed, _) => (ZIO.logInfo("Approximate (HNSW) index built") @@ LogContext.kv("elapsedSeconds" -> elapsed.toSeconds)))
          )
    )(index => LMDB.collectionDrop(index.collection.name).orDieWith(err => new RuntimeException(err.toString)))(use)
  }

  case class VectorIndexAcquireFailure(message: String) extends Exception(message)

  // -------------------------------------------------------------------------------------------------------------------
  /** One whole run, `progress` updated as it goes. Interruptible : the faces already matched keep their result, the
    * scratch index is dropped.
    */
  def run(profile: FaceMatchingProfile, progress: Ref[FaceInferenceProgress]): ZIO[MediaService & LMDB, Exception, FaceInferenceProgress] =
    OperationJournal.journaled(OperationJournal.FaceInferenceId)(runLogic(profile, progress))

  private def runLogic(profile: FaceMatchingProfile, progress: Ref[FaceInferenceProgress]): ZIO[MediaService & LMDB, Exception, FaceInferenceProgress] =
    ZIO.logSpan("Infer person identification from faces features and already identified faces") {
      for {
        _                <- progress.set(FaceInferenceProgress(profile = Some(profile.toString)))
        loadStarted      <- Clock.nanoTime
        knownFaces       <- featuresForIdentifiedFaces()
        _                <- progress.update(_.copy(knownCount = knownFaces.size))
        ignoredFaces     <- featuresForIgnoredFaces()
        _                <- progress.update(_.copy(ignoredCount = ignoredFaces.size))
        unknownFaces     <- featuresForUnknowFaces()
        loadFinished     <- Clock.nanoTime
        _                <- (ZIO.logInfo("Faces and features loaded from the database") @@ LogContext.kv("elapsedSeconds" -> (loadFinished - loadStarted) / 1000000000L))
        alreadyInferred   = unknownFaces.count((face, _) => face.inferredIdentifiedPersonId.isDefined)
        // don't re-infer faces the user marked as ignored
        tocheck           = unknownFaces.filterNot((face, _) => face.inferredIgnore.contains(true))
        _                <- progress.update(
                              _.copy(phase = FaceInferencePhase.Indexing, unknownCount = unknownFaces.size, alreadyInferredCount = alreadyInferred, toCheckCount = tocheck.size)
                            )
        knownFaceById     = knownFaces.map((face, _) => face.faceId -> face).toMap
        facesPerPerson    = knownFaces.flatMap((face, _) => face.identifiedPersonId).groupBy(identity).map((personId, occurrences) => personId -> occurrences.size)
        // nobody identified yet : nothing to match against (and no index can be built over nothing)
        searched         <- if (knownFaces.isEmpty) ZIO.succeed((Duration.Zero, ()))
                            else withKnownFacesVectorIndex(knownFaces) { vectorIndex =>
                              progress.update(_.copy(phase = FaceInferencePhase.Matching)) *>
                                zio.stream.ZStream
                                  .from(tocheck)
                                  // One graph walk is single-threaded, so the parallelism has to come from running several
                                  // faces at once; the LMDB writes they trigger are serialized by the database itself.
                                  .mapZIOParUnordered(searchParallelism)((face, faceFeatures) =>
                                    identifyFaceWithConsensus(profile, vectorIndex, knownFaceById, ignoredFaces, facesPerPerson)(face, faceFeatures)
                                      .tap(fresh => progress.update(p => p.copy(checkedCount = p.checkedCount + 1, newlyInferredCount = p.newlyInferredCount + (if (fresh) 1 else 0))))
                                  )
                                  .runDrain
                                  .timed
                            }
        (searchElapsed, _) = searched
        _                <- (ZIO.logInfo("Faces matched against the index") @@ LogContext.kv("count" -> tocheck.size, "elapsedSeconds" -> searchElapsed.toSeconds))
        _                <- progress.update(_.copy(phase = FaceInferencePhase.Clearing))
        evaluatedFaceIds  = unknownFaces.map((face, _) => face.faceId).toSet
        clearedCount     <- clearStaleInferences(evaluatedFaceIds)
        finished         <- progress.updateAndGet(_.copy(phase = FaceInferencePhase.Done, clearedCount = clearedCount))
        _                <- ZIO.logInfo("Done")
      } yield finished
    }

  /** Clears the inferred person of every unconfirmed face this run could not evaluate - no vector from the current
    * model (the face recognizer found no face in its crop, often a false detection, or the face is below its minimum
    * size), or below `minimumFaceSize`. Such a guess was made by an earlier run, possibly with another model, and
    * nothing supports it anymore : left alone it would sit in the review queue forever, since inference never
    * revisits that face. Only the guess goes (person, confidence, date) : `inferredIgnore` is the user's own decision
    * and stays, and confirmed identifications are never touched.
    */
  def clearStaleInferences(evaluatedFaceIds: Set[FaceId]): ZIO[MediaService, Exception, Int] = {
    def isStale(face: Face) = face.identifiedPersonId.isEmpty && face.inferredIdentifiedPersonId.isDefined && !evaluatedFaceIds.contains(face.faceId)
    for {
      // collected first : the faces collection is not walked while it is being written to
      stale   <- MediaService.faceList().filter(isStale).runCollect
      cleared <- ZIO.foreach(stale) { face =>
                   // read again, the face may have been confirmed since
                   MediaService.faceGet(face.faceId).flatMap {
                     case Some(current) if isStale(current) =>
                       MediaService
                         .faceUpdate(current.faceId, current.copy(inferredIdentifiedPersonId = None, inferredIdentifiedPersonConfidence = None, inferredTimestamp = None))
                         .as(1)
                     case _                                 => ZIO.succeed(0)
                   }
                 }
    } yield cleared.sum
  }
}
