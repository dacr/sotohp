package fr.janalyse.sotohp.service.model

import fr.janalyse.sotohp.model.MediaAccessKey

import java.time.OffsetDateTime

/** What a synchronization run is busy with. A run walks every store first (`Scanning` : new files
  * get their original, state and media records, nothing heavy), then makes the medias found never
  * synchronized available (`Processing` : normalization, miniatures, location/place deduction, search
  * engine publication - no AI model involved, so it is quick), then runs the AI models on the medias
  * pending analysis (`Analysing` : faces, objects, visual similarity, captions), one model at a time
  * over chunks of medias. Splitting it that way gives each phase a known total, hence a progress bar
  * and a remaining time.
  */
enum SynchronizePhase {
  case Idle, Scanning, Processing, Analysing, Stopping
}

enum SynchronizeOutcome {
  case Completed, Stopped, Failed
}

/** Something that went wrong without stopping the run : an unreadable file, a failed processor... */
case class SynchronizeProblem(
  at: OffsetDateTime,
  message: String,
  path: Option[String]
)

case class SynchronizeCurrentMedia(
  accessKey: MediaAccessKey,
  path: String
)

/** The AI model pass running over the current chunk of medias pending analysis. */
case class SynchronizeAnalysisStep(
  name: String,         // "Faces", "Objects", "Similarity", "Captions"
  index: Int,           // 1-based
  count: Int,           // passes per chunk
  processedCount: Long, // medias of the chunk this pass went through
  totalCount: Long      // medias of the chunk
)

/** Summary of the last finished run, kept until the next one finishes. */
case class SynchronizeRun(
  addedThoseLastDays: Option[Int],
  startedAt: OffsetDateTime,
  finishedAt: OffsetDateTime,
  outcome: SynchronizeOutcome,
  checkedCount: Long,
  movedCount: Long,
  toProcessCount: Long,
  processedCount: Long,
  toAnalyseCount: Long,
  analysedCount: Long,
  analysisDeferredCount: Long,
  problemCount: Long,
  failure: Option[String]
)

case class SynchronizeStatus(
  running: Boolean,
  phase: SynchronizePhase,
  addedThoseLastDays: Option[Int],
  startedAt: Option[OffsetDateTime],
  lastUpdated: Option[OffsetDateTime],
  storeCount: Int,
  storeIndex: Int,             // 1-based index of the store being scanned, 0 before the first one
  currentStore: Option[String],
  checkedCount: Long,          // files looked at
  unreadableCount: Long,       // files found but impossible to read as a media
  movedCount: Long,            // known originals found at another path, relinked with all their data
  toProcessCount: Long,        // never synchronized medias found so far, the processing phase total
  processedCount: Long,        // medias that went through the local processors
  indexedCount: Long,          // medias published to the search engine and marked synchronized
  processingStartedAt: Option[OffsetDateTime],
  toAnalyseCount: Long,        // medias pending analysis (from this run or earlier ones), the analysing phase total
  analysedCount: Long,         // medias every AI model went through, published again
  analysisDeferredCount: Long, // medias left pending analysis for the next run (AI server down, stop requested)
  analysisStartedAt: Option[OffsetDateTime],
  analysisStep: Option[SynchronizeAnalysisStep],
  remainingSeconds: Option[Long], // estimation of the current phase, only while processing or analysing
  currentMedia: Option[SynchronizeCurrentMedia],
  unavailableSteps: List[String], // remote steps skipped for the rest of the run, their server looks down
  problemCount: Long,
  problems: List[SynchronizeProblem], // the most recent ones, newest first
  lastRun: Option[SynchronizeRun]
)

object SynchronizeStatus {
  val maxProblems = 20

  val empty: SynchronizeStatus = SynchronizeStatus(
    running = false,
    phase = SynchronizePhase.Idle,
    addedThoseLastDays = None,
    startedAt = None,
    lastUpdated = None,
    storeCount = 0,
    storeIndex = 0,
    currentStore = None,
    checkedCount = 0,
    unreadableCount = 0,
    movedCount = 0,
    toProcessCount = 0,
    processedCount = 0,
    indexedCount = 0,
    processingStartedAt = None,
    toAnalyseCount = 0,
    analysedCount = 0,
    analysisDeferredCount = 0,
    analysisStartedAt = None,
    analysisStep = None,
    remainingSeconds = None,
    currentMedia = None,
    unavailableSteps = Nil,
    problemCount = 0,
    problems = Nil,
    lastRun = None
  )

  /** Remaining time of the current phase.
    *
    * Processing : from the pace of the last completed medias (a sliding window, so it follows a slowing
    * down or speeding up), the media in progress counting as a lower bound of that pace : a stalled run
    * sees its estimation grow instead of freezing.
    *
    * Analysing : from the pace of the chunks done so far (unknown until the first one is done, the
    * passes of a chunk being far from equally fast), never less than the chunks after the current one.
    *
    * @param completions
    *   epoch millis of the phase start then, when processing, of each completed media, oldest first ;
    *   when analysing, of the last completed chunk
    */
  def estimateRemainingSeconds(status: SynchronizeStatus, completions: Seq[Long], nowMillis: Long): Option[Long] =
    status.phase match {
      case SynchronizePhase.Processing =>
        val remaining = status.toProcessCount - status.processedCount
        if (remaining <= 0 || completions.size < 2) None
        else {
          val sinceLast  = math.max(0L, nowMillis - completions.last).toDouble
          val windowPace = (completions.last - completions.head).toDouble / (completions.size - 1)
          val pace       = math.max(windowPace, (nowMillis - completions.head).toDouble / completions.size)
          Some(math.max(0L, math.round((remaining * pace - math.min(sinceLast, pace)) / 1000d)))
        }
      case SynchronizePhase.Analysing  =>
        val done      = status.analysedCount + status.analysisDeferredCount
        val remaining = status.toAnalyseCount - done
        if (remaining <= 0 || done <= 0 || completions.size < 2) None
        else {
          val pace      = (completions.last - completions.head).toDouble / done
          val sinceLast = math.max(0L, nowMillis - completions.last).toDouble
          val inChunk   = math.min(remaining, status.analysisStep.map(_.totalCount).getOrElse(0L))
          Some(math.max(0L, math.round(math.max(remaining * pace - sinceLast, (remaining - inChunk) * pace) / 1000d)))
        }
      case _                           => None
    }
}
