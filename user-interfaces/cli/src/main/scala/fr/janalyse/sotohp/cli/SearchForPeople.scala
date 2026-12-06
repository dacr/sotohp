package fr.janalyse.sotohp.cli

import fr.janalyse.sotohp.core.*
import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.search.SearchService
import fr.janalyse.sotohp.service.{MediaService, MediaTuple}
import wvlet.airframe.ulid.ULID
import zio.*
import zio.lmdb.LMDB

import java.awt.image.BufferedImage
import java.time.temporal.IsoFields
import java.time.{LocalDate, Year, YearMonth}
import scala.io.AnsiColor.*

/*
 * Search for photos containing the specified people.
 *
 * Each argument identifies a person, either by:
 *   - its raw PersonId (a ULID), or
 *   - its name using the "Firstname:Lastname" form (case-insensitive), which is
 *     resolved to the corresponding PersonId.
 *
 * Only user-identified faces count (an inferred, not yet confirmed, identification is ignored).
 *
 * Options:
 *   --check / --dry-run / -n          only report the matching photos, without copying anything.
 *   --contains / --any                keep photos containing all the given people, anyone else allowed
 *                                     (default: the given people must be the only identified people).
 *   --max-others=N                    allow up to N other identified people in the photo.
 *   --no-unknown-faces                reject photos holding faces that are not identified.
 *   --min-face-size=P                 each given person's face must cover at least P % of the photo area.
 *   --max-face-size=P                 each given person's face must cover at most P % of the photo area.
 *   --from=YYYY[-MM[-DD]]             keep photos taken on or after this date.
 *   --to=YYYY[-MM[-DD]]               keep photos taken on or before this date (whole period included).
 *   --per=year|month|week|day         sample the photos by time period ...
 *   --max-per-period=N                ... keeping at most N randomly chosen photos per period (default 1).
 *   --limit=N                         keep at most N randomly chosen photos in the end.
 *   --seed=N                          random seed, to reproduce a previous sampling (logged otherwise).
 *   --max-size=N                      shrink copied photos so that their longest side is at most N pixels,
 *                                     keeping the aspect ratio (smaller photos are never enlarged).
 *   --quality=Q                       JPEG quality of the copied photos, from 0 to 100 (default 90).
 *   --keep-metadata                   copy the original files untouched (no resizing, metadata kept).
 *   --min-sharpness=S                 reject photos where a given person's face is blurry : its sharpness score
 *                                     (variance of the Laplacian of the face crop) is below S. Applied before
 *                                     the sampling, so another photo of the period gets picked instead.
 *   --debug-sharpness[=N]             export N face crops (default 30) spread over the sharpness range, named
 *                                     after their score, to help choosing the --min-sharpness threshold.
 *
 * The sharpness percentiles are reported whenever it is measured (--check, --min-sharpness, --debug-sharpness).
 *
 * Unless --keep-metadata is given, copied photos are re-encoded as JPEG without any metadata (EXIF, XMP,
 * GPS, embedded thumbnail...), the pixels being rotated according to the photo orientation so it still
 * shows the right way up.
 */
object SearchForPeople extends CommonsCLI {

  override def run =
    logic
      .provideSome[ZIOAppArgs](
        LMDB.live,
        SearchService.live,
        MediaService.live,
        Scope.default
      )

  // -------------------------------------------------------------------------------------------------------------------

  enum Period(val label: String) {
    case ByYear  extends Period("year")
    case ByMonth extends Period("month")
    case ByWeek  extends Period("week")
    case ByDay   extends Period("day")

    def keyOf(date: LocalDate): String = this match {
      case ByYear  => f"${date.getYear}%04d"
      case ByMonth => f"${date.getYear}%04d-${date.getMonthValue}%02d"
      case ByWeek  => f"${date.get(IsoFields.WEEK_BASED_YEAR)}%04d-W${date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}%02d"
      case ByDay   => date.toString
    }
  }

  case class Criteria(
    people: Set[PersonId],
    checkOnly: Boolean = false,
    maxOthers: Option[Int] = Some(0), // None : any number of other identified people
    noUnknownFaces: Boolean = false,
    minFaceSize: Option[Double] = None, // fraction of the photo area (0..1)
    maxFaceSize: Option[Double] = None,
    from: Option[LocalDate] = None,
    to: Option[LocalDate] = None,
    per: Option[Period] = None,
    maxPerPeriod: Int = 1,
    limit: Option[Int] = None,
    seed: Long = scala.util.Random.nextLong(),
    maxSize: Option[Int] = None,  // longest side of the copied photos, in pixels
    quality: Double = 0.9,        // JPEG quality of the copied photos (0..1)
    keepMetadata: Boolean = false, // copy the original files untouched
    minSharpness: Option[Double] = None,
    debugSharpness: Option[Int] = None // number of face crops to export, spread over the sharpness range
  ) {
    def needSharpness: Boolean = minSharpness.isDefined || debugSharpness.isDefined || checkOnly
  }

  /** A kept photo, with the largest face of each given person and, once measured, the sharpness of these faces. */
  case class Found(mediaTuple: MediaTuple, date: LocalDate, targetFaces: List[Face], faceScores: List[(Face, Double)] = Nil) {

    /** The photo is as sharp as its blurriest target face; None when no face crop could be measured. */
    def sharpness: Option[Double] = faceScores.map(_._2).minOption
  }

  /** Why candidate photos were dropped, for the final report. */
  case class Rejections(
    staleFaces: Int = 0,     // face records naming the person, no longer referenced by their photo
    missingMedia: Int = 0,   // face records whose photo is not (or no longer) a known media
    otherPeople: Int = 0,
    unknownFaces: Int = 0,
    faceSize: Int = 0,
    dateRange: Int = 0,
    blurry: Int = 0
  )

  // -------------------------------------------------------------------------------------------------------------------

  private def faceArea(face: Face): Double = face.box.width.value * face.box.height.value

  /** Check one candidate photo against the criteria, returning either the rejection reason or the kept photo. */
  def evaluate(criteria: Criteria)(originalId: OriginalId): ZIO[MediaService, Exception, Either[Rejections => Rejections, Found]] = {
    for {
      maybeMedia <- MediaService.mediaGet(originalId)
      maybeFaces <- MediaService.originalFaces(originalId).when(maybeMedia.isDefined).map(_.flatten)
    } yield maybeMedia match {
      case None             => Left(r => r.copy(missingMedia = r.missingMedia + 1))
      case Some(mediaTuple) =>
        val faces            = maybeFaces.map(_.faces).getOrElse(Nil)
        val identified       = faces.flatMap(_.identifiedPersonId).toSet
        val othersCount      = (identified -- criteria.people).size
        val unknownCount     = faces.count(_.identifiedPersonId.isEmpty)
        val targetFaces      = criteria.people.toList.flatMap(person => faces.filter(_.identifiedPersonId.contains(person)).maxByOption(faceArea))
        val targetFaceAreas  = targetFaces.map(faceArea)
        val date             = mediaTuple.media.timestamp.toLocalDate
        def sizeOk(a: Double) = criteria.minFaceSize.forall(a >= _) && criteria.maxFaceSize.forall(a <= _)

        if (!criteria.people.subsetOf(identified)) Left(r => r.copy(staleFaces = r.staleFaces + 1))
        else if (criteria.maxOthers.exists(othersCount > _)) Left(r => r.copy(otherPeople = r.otherPeople + 1))
        else if (criteria.noUnknownFaces && unknownCount > 0) Left(r => r.copy(unknownFaces = r.unknownFaces + 1))
        else if (!targetFaceAreas.forall(sizeOk)) Left(r => r.copy(faceSize = r.faceSize + 1))
        else if (criteria.from.exists(date.isBefore) || criteria.to.exists(date.isAfter)) Left(r => r.copy(dateRange = r.dateRange + 1))
        else Right(Found(mediaTuple, date, targetFaces))
    }
  }

  // -------------------------------------------------------------------------------------------------------------------
  // Face sharpness : variance of the Laplacian (edge strength spread) of the face crop, higher is sharper.

  /** Side of the square the face crops are brought to, so that scores are comparable whatever the face size. */
  val SharpnessSize = 256

  /** Sharpness score of a face image : the central 80 % (less background, whose bokeh is wanted) is brought to a fixed
    * size, turned to grey levels, lightly blurred (so that noise and JPEG grain don't pass for details), then the
    * variance of its Laplacian is computed.
    */
  def sharpnessOf(image: BufferedImage): Option[Double] = {
    val marginX = image.getWidth / 10
    val marginY = image.getHeight / 10
    val center  = image.getSubimage(marginX, marginY, image.getWidth - 2 * marginX, image.getHeight - 2 * marginY)
    if (center.getWidth < 8 || center.getHeight < 8) None
    else {
      val scaled  = BasicImaging.resize(center, SharpnessSize, SharpnessSize)
      val (w, h)  = (scaled.getWidth, scaled.getHeight)
      if (w < 8 || h < 8) None
      else {
        val gray    = Array.tabulate(h, w) { (y, x) =>
          val rgb = scaled.getRGB(x, y)
          0.299d * ((rgb >> 16) & 0xff) + 0.587d * ((rgb >> 8) & 0xff) + 0.114d * (rgb & 0xff)
        }
        val blurred = Array.ofDim[Double](h, w)
        for (y <- 1 until h - 1; x <- 1 until w - 1)
          blurred(y)(x) = (gray(y - 1)(x - 1) + 2 * gray(y - 1)(x) + gray(y - 1)(x + 1)
            + 2 * gray(y)(x - 1) + 4 * gray(y)(x) + 2 * gray(y)(x + 1)
            + gray(y + 1)(x - 1) + 2 * gray(y + 1)(x) + gray(y + 1)(x + 1)) / 16d
        var sum   = 0d
        var sumSq = 0d
        var n     = 0
        for (y <- 2 until h - 2; x <- 2 until w - 2) {
          val laplacian = blurred(y - 1)(x) + blurred(y + 1)(x) + blurred(y)(x - 1) + blurred(y)(x + 1) - 4 * blurred(y)(x)
          sum += laplacian
          sumSq += laplacian * laplacian
          n += 1
        }
        val mean  = sum / n
        Some(sumSq / n - mean * mean)
      }
    }
  }

  /** Sharpness of a face, measured on its cached crop; None when the crop is missing or unreadable. */
  def faceSharpness(face: Face): UIO[Option[Double]] =
    ZIO
      .attemptBlocking(Option.when(face.path.file.exists())(BasicImaging.load(face.path.path)).flatMap(sharpnessOf))
      .catchAll(error => ZIO.logWarning(s"Couldn't measure the sharpness of face ${face.faceId} : ${error.getMessage}").as(None))

  def measureSharpness(found: List[Found]): UIO[List[Found]] =
    ZIO
      .foreachPar(found)(f =>
        ZIO
          .foreach(f.targetFaces)(face => faceSharpness(face).map(_.map(face -> _)))
          .map(scores => f.copy(faceScores = scores.flatten))
      )
      .withParallelism(java.lang.Runtime.getRuntime.availableProcessors())

  /** Copy count face crops spread evenly over the measured sharpness range, named after their score, to help choosing
    * a --min-sharpness threshold : browsing them in name order shows where blur starts.
    */
  def exportSharpnessDebug(found: List[Found], count: Int) = {
    val scored    = found.flatMap(_.faceScores).sortBy(_._2).toVector
    val picked    =
      if (scored.size <= count) scored
      else (0 until count).map(i => scored((i.toLong * (scored.size - 1) / math.max(1, count - 1)).toInt)).distinct
    val targetDir = outputDirectory("sharpness-debug")
    ZIO.attemptBlocking(java.nio.file.Files.createDirectories(targetDir)) *>
      ZIO.foreachDiscard(picked) { (face, score) =>
        ZIO.attemptBlocking {
          val destination = targetDir.resolve(s"sharpness-${"%06.1f".formatLocal(java.util.Locale.ROOT, score)}-${face.faceId}.${face.path.extension}")
          java.nio.file.Files.copy(face.path.path, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
      } *>
      ZIO.logInfo("Sharpness debug face crops exported") @@ LogContext.kv("count" -> picked.size, "directory" -> targetDir.toString)
  }

  /** Percentiles of the photos sharpness, to help choosing a --min-sharpness threshold. */
  def sharpnessSummary(found: List[Found]): Option[String] = {
    val scores = found.flatMap(_.sharpness).sorted.toVector
    Option.when(scores.nonEmpty) {
      def at(p: Double) = scores(math.min(scores.size - 1, (p * scores.size).toInt))
      f"min ${scores.head}%.0f, p10 ${at(0.10)}%.0f, p25 ${at(0.25)}%.0f, median ${at(0.50)}%.0f, p75 ${at(0.75)}%.0f, max ${scores.last}%.0f"
    }
  }

  /** Photos holding a user-identified face of every given person, according to the face records. */
  def candidates(people: Set[PersonId]): ZIO[MediaService, Exception, (faceCount: Int, originalIds: List[OriginalId])] =
    MediaService
      .faceList()
      .filter(face => face.identifiedPersonId.exists(people.contains))
      .runFold(Map.empty[OriginalId, Set[PersonId]] -> 0) { case ((acc, count), face) =>
        (acc + (face.originalId -> (acc.getOrElse(face.originalId, Set.empty) ++ face.identifiedPersonId)), count + 1)
      }
      .map((byOriginal, count) => (faceCount = count, originalIds = byOriginal.collect { case (id, found) if found == people => id }.toList))

  /** Random sampling : at most maxPerPeriod photos per period, then at most limit photos overall, in chronological order. */
  def sample(criteria: Criteria, found: List[Found]): List[Found] = {
    val random    = scala.util.Random(criteria.seed)
    val perPeriod = criteria.per match {
      case None         => found
      case Some(period) => found.groupBy(f => period.keyOf(f.date)).values.toList.flatMap(group => random.shuffle(group).take(criteria.maxPerPeriod))
    }
    val limited   = criteria.limit.map(n => random.shuffle(perPeriod).take(n)).getOrElse(perPeriod)
    limited.sortBy(_.mediaTuple.media.timestamp.toInstant)
  }

  def search(criteria: Criteria) =
    for {
      (faceCount, originalIds) <- candidates(criteria.people)
      evaluated                <- ZIO.foreach(originalIds)(evaluate(criteria))
      rejected                  = evaluated.collect { case Left(reject) => reject }.foldLeft(Rejections())((r, reject) => reject(r))
      kept                      = evaluated.collect { case Right(found) => found }
      measured                 <- if (criteria.needSharpness) measureSharpness(kept) else ZIO.succeed(kept)
      // a photo whose faces couldn't be measured is kept, its sharpness being unknown
      (found, blurry)           = measured.partition(f => criteria.minSharpness.forall(min => f.sharpness.forall(_ >= min)))
      rejections                = rejected.copy(blurry = blurry.size)
      _                        <- ZIO.foreachDiscard(criteria.debugSharpness)(count => exportSharpnessDebug(measured, count))
      sampled                   = sample(criteria, found)
      _                        <- report(criteria, faceCount, originalIds.size, rejections, measured, found.size, sampled)
    } yield sampled

  // -------------------------------------------------------------------------------------------------------------------

  def report(criteria: Criteria, faceCount: Int, candidateCount: Int, rejections: Rejections, measured: List[Found], matchingCount: Int, sampled: List[Found]) = {
    import rejections.*
    val unmeasured         = if (criteria.needSharpness) measured.count(_.sharpness.isEmpty) else 0
    val distributionPeriod = criteria.per.getOrElse(Period.ByYear)
    val distribution       = sampled.groupBy(f => distributionPeriod.keyOf(f.date)).view.mapValues(_.size).toList.sortBy(_._1)
    def line(color: String, text: String) = Console.printLine(s"$color$text$RESET")
    for {
      _ <- Console.printLine("-----------------------------------------------------------------------------------------")
      _ <- line(GREEN, s"- $faceCount identified faces of the given people, spread over $candidateCount photos holding them all")
      _ <- line(YELLOW, s"  - $staleFaces stale face records (their photo no longer references them)").when(staleFaces > 0)
      _ <- line(YELLOW, s"  - $missingMedia photos not found in the media list").when(missingMedia > 0)
      _ <- line(YELLOW, s"  - $otherPeople rejected : too many other identified people").when(otherPeople > 0)
      _ <- line(YELLOW, s"  - $unknownFaces rejected : holding unidentified faces").when(unknownFaces > 0)
      _ <- line(YELLOW, s"  - $faceSize rejected : face size out of range").when(faceSize > 0)
      _ <- line(YELLOW, s"  - $dateRange rejected : out of the date range").when(dateRange > 0)
      _ <- line(YELLOW, s"  - $blurry rejected : blurry faces (sharpness below ${criteria.minSharpness.getOrElse(0d)})").when(blurry > 0)
      _ <- ZIO.foreachDiscard(sharpnessSummary(measured))(summary => line(BLUE, s"- face sharpness of the ${measured.size} photos before its filter : $summary"))
      _ <- line(YELLOW, s"  - $unmeasured photos with no measurable face crop (kept)").when(unmeasured > 0)
      _ <- line(GREEN, s"- $matchingCount photos matching the criteria")
      _ <- line(GREEN, s"- ${sampled.size} photos selected after sampling (seed ${criteria.seed})").when(criteria.per.isDefined || criteria.limit.isDefined)
      _ <- line(BLUE, s"Selected photos by ${distributionPeriod.label} :")
      _ <- ZIO.foreachDiscard(distribution)((key, count) => line(GREEN, s"  $key : $count"))
      _ <- Console.printLine("-----------------------------------------------------------------------------------------")
      _ <- line(BOLD + GREEN, s"Total found : ${sampled.size} photos")
    } yield ()
  }

  /** Sanitize a bag name so it can be used in a file name : accents removed (é -> e), lower-cased, ligatures expanded
    * (œ -> oe), and every remaining character which is not a letter or a digit is replaced by a minus.
    */
  def sanitizeForFileName(input: String): String =
    java.text.Normalizer
      .normalize(input, java.text.Normalizer.Form.NFKD)
      .replaceAll("\\p{M}+", "")
      .toLowerCase(java.util.Locale.ROOT)
      .replace("œ", "oe")
      .replace("æ", "ae")
      .replace("ß", "ss")
      .replace("ø", "o")
      .replace("ł", "l")
      .replaceAll("[^a-z0-9]+", "-")
      .replaceAll("^-+|-+$", "")

  /** Re-encode a photo as a metadata free JPEG, turned the way it is meant to be seen, and optionally shrunk. */
  def exportLight(criteria: Criteria, mediaTuple: MediaTuple, destination: java.nio.file.Path): Unit = {
    val media    = mediaTuple.media
    val rotation = media.orientation.orElse(media.original.orientation).map(_.rotationDegrees).getOrElse(0)
    val image    = BasicImaging.load(media.original.absoluteMediaPath)
    val longest  = math.max(image.getWidth, image.getHeight)
    val resized  = criteria.maxSize.filter(_ < longest) match {
      case Some(max) =>
        val ratio = max.toDouble / longest
        BasicImaging.resize(image, math.max(1, math.round(image.getWidth * ratio).toInt), math.max(1, math.round(image.getHeight * ratio).toInt))
      case None      => image
    }
    val rotated  = BasicImaging.rotate(resized, rotation.toDouble)
    // The writer is given no metadata, so none of the original's (EXIF, XMP, GPS, thumbnail) is carried over.
    BasicImaging.save(destination, rotated, Some(criteria.quality))
  }

  /** Output base names (no extension) : "yyyy-MM-dd-bagname-num" from the shooting date and the bag name ("yyyy-MM-dd-num"
    * without a bag), num counting from 1 the photos sharing the same date and bag, in chronological order.
    */
  /** Leading date(s) of an already sanitized bag name : yyyy, yyyy-MM, yyyy-MM-dd or yyyyMMdd, possibly repeated (date ranges). */
  val bagNameDatePrefix = "^((19|20)\\d{2}(-?(0[1-9]|1[0-2])(-?(0[1-9]|[12]\\d|3[01]))?)?(-|$))+"

  def outputNames(selected: List[Found]): List[(Found, String)] = {
    val prefixes = selected.map { found =>
      val date = found.mediaTuple.media.timestamp.toLocalDate.toString
      // the bag name date prefix, if any, is dropped as the shooting date already leads the name
      val bag  = found.mediaTuple.media.bag.map(bag => sanitizeForFileName(bag.name.text).replaceFirst(bagNameDatePrefix, "")).filter(_.nonEmpty)
      found -> (date :: bag.toList).mkString("-")
    }
    prefixes
      .foldLeft((Map.empty[String, Int], List.empty[(Found, String)])) { case ((seen, acc), (found, prefix)) =>
        val num = seen.getOrElse(prefix, 0) + 1
        (seen.updated(prefix, num), (found -> f"$prefix-$num%03d") :: acc)
      }
      ._2
      .reverse
  }

  /** A new timestamped directory under out/. */
  def outputDirectory(prefix: String): java.nio.file.Path = {
    val timestamp = java.time.format.DateTimeFormatter
      .ofPattern("yyyyMMdd'T'HHmmss")
      .format(java.time.LocalDateTime.now())
    java.nio.file.Paths.get("out", s"$prefix-$timestamp")
  }

  def copy(criteria: Criteria, selected: List[Found]) = {
    val targetDir = outputDirectory("searched-people-results")
    ZIO.attemptBlocking(java.nio.file.Files.createDirectories(targetDir)) *>
      ZIO.foreachDiscard(outputNames(selected)) { (found, baseName) =>
        val mediaTuple = found.mediaTuple
        val source     = mediaTuple.media.original.absoluteMediaPath
        val extension  = BasicImaging.fileTypeFromName(source).map(ext => s".$ext").getOrElse("")
        val rawCopy    = ZIO.attemptBlocking {
          java.nio.file.Files.copy(source, targetDir.resolve(s"$baseName$extension"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }.unit
        if (criteria.keepMetadata) rawCopy
        else
          ZIO
            .attemptBlocking(exportLight(criteria, mediaTuple, targetDir.resolve(s"$baseName.jpg")))
            .catchAll(error => ZIO.logWarning(s"Couldn't re-encode $source, copied as is : ${error.getMessage}") *> rawCopy)
      } *>
      ZIO.logInfo("Selected photos copied") @@ LogContext.kv("count" -> selected.size, "directory" -> targetDir.toString)
  }

  // -------------------------------------------------------------------------------------------------------------------

  /** Resolve a "Firstname:Lastname" argument to a PersonId by looking it up in the known people. */
  def resolvePersonByName(firstName: String, lastName: String): ZIO[MediaService, Exception, PersonId] = {
    val wantedFirst = firstName.trim.toLowerCase
    val wantedLast  = lastName.trim.toLowerCase
    MediaService
      .personList()
      .filter(person => person.firstName.text.toLowerCase == wantedFirst && person.lastName.text.toLowerCase == wantedLast)
      .runCollect
      .flatMap {
        case matches if matches.isEmpty  =>
          ZIO.fail(new IllegalArgumentException(s"No person found with name $firstName $lastName"))
        case matches if matches.size > 1 =>
          ZIO.fail(new IllegalArgumentException(s"Ambiguous name $firstName $lastName matches ${matches.size} people: ${matches.map(_.id).mkString(", ")}"))
        case matches                     =>
          ZIO.succeed(matches.head.id)
      }
  }

  /** Turn a single CLI argument into a PersonId, accepting either a raw ULID or a "Firstname:Lastname" name. */
  def resolvePersonArg(arg: String): ZIO[MediaService, Exception, PersonId] = {
    arg.split(":", 2) match {
      case Array(firstName, lastName) => resolvePersonByName(firstName, lastName)
      case _                          => ZIO.attempt(PersonId(ULID(arg.trim.toUpperCase))).refineToOrDie[Exception]
    }
  }

  /** A date bound given as YYYY, YYYY-MM or YYYY-MM-DD; an upper bound covers the whole given period. */
  def parseDateBound(text: String, upper: Boolean): LocalDate = text.length match {
    case 4  => if (upper) Year.parse(text).atMonth(12).atEndOfMonth() else Year.parse(text).atDay(1)
    case 7  => if (upper) YearMonth.parse(text).atEndOfMonth() else YearMonth.parse(text).atDay(1)
    case _  => LocalDate.parse(text)
  }

  def parseFlags(people: Set[PersonId], flags: List[String]): IO[IllegalArgumentException, Criteria] =
    ZIO.attempt {
      flags.foldLeft(Criteria(people)) { (criteria, flag) =>
        flag.split("=", 2) match {
          case Array("--")                             => criteria // mill's arguments separator, passed through
          case Array("--check" | "--dry-run" | "-n")   => criteria.copy(checkOnly = true)
          case Array("--contains" | "--any")           => criteria.copy(maxOthers = None)
          case Array("--max-others", n)                => criteria.copy(maxOthers = Some(n.toInt))
          case Array("--no-unknown-faces")             => criteria.copy(noUnknownFaces = true)
          case Array("--min-face-size", percent)       => criteria.copy(minFaceSize = Some(percent.toDouble / 100d))
          case Array("--max-face-size", percent)       => criteria.copy(maxFaceSize = Some(percent.toDouble / 100d))
          case Array("--from", date)                   => criteria.copy(from = Some(parseDateBound(date, upper = false)))
          case Array("--to", date)                     => criteria.copy(to = Some(parseDateBound(date, upper = true)))
          case Array("--per", period)                  =>
            criteria.copy(per = Some(Period.values.find(_.label == period).getOrElse(throw IllegalArgumentException(s"Unknown period $period, use year, month, week or day"))))
          case Array("--max-per-period", n)            => criteria.copy(maxPerPeriod = n.toInt)
          case Array("--limit", n)                     => criteria.copy(limit = Some(n.toInt))
          case Array("--seed", n)                      => criteria.copy(seed = n.toLong)
          case Array("--max-size", n)                  =>
            val size = n.toInt
            if (size < 1) throw IllegalArgumentException(s"--max-size must be a positive number of pixels, got $n")
            criteria.copy(maxSize = Some(size))
          case Array("--quality", q)                   =>
            val quality = q.toDouble
            if (quality < 0 || quality > 100) throw IllegalArgumentException(s"--quality must be between 0 and 100, got $q")
            criteria.copy(quality = quality / 100d)
          case Array("--keep-metadata")                => criteria.copy(keepMetadata = true)
          case Array("--min-sharpness", n)             => criteria.copy(minSharpness = Some(n.toDouble))
          case Array("--debug-sharpness")              => criteria.copy(debugSharpness = Some(30))
          case Array("--debug-sharpness", n)           => criteria.copy(debugSharpness = Some(n.toInt))
          case _                                       => throw IllegalArgumentException(s"Unknown option $flag")
        }
      }
    }.refineOrDie { case e: IllegalArgumentException => e; case e: java.time.DateTimeException => IllegalArgumentException(e.getMessage) }

  // -------------------------------------------------------------------------------------------------------------------
  val logic = ZIO.logSpan("Search for some people in photos") {
    for {
      allGivenArgs       <- getArgs
      (flags, personArgs) = allGivenArgs.toList.partition(arg => arg.startsWith("-"))
      _                  <- ZIO.fail(IllegalArgumentException("At least one person (PersonId or Firstname:Lastname) is required")).when(personArgs.isEmpty)
      people             <- ZIO.foreach(personArgs)(resolvePersonArg).map(_.toSet)
      criteria           <- parseFlags(people, flags)
      selected           <- search(criteria)
      _                  <- copy(criteria, selected).unless(criteria.checkOnly)
    } yield ()
  }

}
