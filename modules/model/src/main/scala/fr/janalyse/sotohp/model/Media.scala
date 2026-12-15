package fr.janalyse.sotohp.model

import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

case class Media(
  original: Original,
  bag: Option[Bag],
  description: Option[MediaDescription],
  starred: Starred,
  keywords: Set[Keyword],
  orientation: Option[Orientation],      // override original's orientation
  shootDateTime: Option[ShootDateTime],  // override original's cameraShotDateTime
  userDefinedLocation: Option[Location], // replace the original's location (user-defined or deducted location)
  deductedLocation: Option[Location],    // location deducted from near-by (time, space) localized photos
  userDefinedPlace: Option[Place],       // replace the deducted place (user-defined or corrected textual place)
  deductedPlace: Option[Place]           // textual place (town/region/country) deduced from the effective location
) {
  def timestamp: OffsetDateTime = Media.computeTimestamp(shootDateTime, bag, original)

  def place: Option[Place] = userDefinedPlace.orElse(deductedPlace)

  // Each source is checked on its own, so a legacy (0, 0) point never hides a valid fallback.
  def location: Option[Location] =
    userDefinedLocation
      .filter(_.isValid)
      .orElse(deductedLocation.filter(_.isValid))
      .orElse(original.location.filter(_.isValid))
      .orElse(bag.flatMap(_.location).filter(_.isValid))

  def allKeywords: Set[Keyword] = keywords ++ bag.toList.flatMap(_.keywords)
}

object Media {

  /** The media timestamp orders the medias : the shooting date to the millisecond, then, under the millisecond,
    * the file name's order, so photos of the same instant (a burst, a camera with no sub-seconds) follow their
    * file names.
    */
  def computeTimestamp(mediaShootDateTime: Option[ShootDateTime], bag: Option[Bag], original: Original): OffsetDateTime = {
    mediaShootDateTime
      .orElse(original.cameraShootDateTime)
      .orElse(bag.flatMap(_.timestamp))
      .map(_.offsetDateTime)
      .getOrElse(original.fileLastModified.offsetDateTime)
      .truncatedTo(ChronoUnit.MILLIS)
      .plusNanos(fileNameOrder(original.mediaPath.fileName))
  }

  private val copyMarker = """\s*\(\d+\)$""".r
  private val lastNumber = """(\d+)\D*$""".r

  /** The file counter of a photo file name (IMG_0042.JPG, 3U2A3404.JPG, DSC_0007(1).JPG...) : its last number, a
    * trailing copy marker "(n)" aside, kept under a million (the nanoseconds of a millisecond), 0 when there is none.
    */
  def fileNameOrder(fileName: String): Int = {
    val dot  = fileName.lastIndexOf('.')
    val stem = copyMarker.replaceFirstIn(if (dot > 0) fileName.take(dot) else fileName, "")
    lastNumber.findFirstMatchIn(stem).map(_.group(1).takeRight(6).toInt).getOrElse(0)
  }
}
