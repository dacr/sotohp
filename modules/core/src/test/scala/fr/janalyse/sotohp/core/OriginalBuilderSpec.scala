package fr.janalyse.sotohp.core

import fr.janalyse.sotohp.core.OriginalBuilder.*
import fr.janalyse.sotohp.model.*
import zio.*
import zio.ZIO.*
import zio.test.*

import java.time.{Instant, OffsetDateTime}
import scala.jdk.CollectionConverters.*

object OriginalBuilderSpec extends ZIOSpecDefault with TestDatasets {
  override def spec = testLogic

  val testLogic =
    suite("Original builder for photos")(
      test("read media meta data")(
        for {
          metadata <- readDrewMetadata(dataset1Example1)
        } yield assertTrue(
          metadata.getDirectories.asScala.nonEmpty
        )
      ),
      test("exif date time can be parsed")(
        assertTrue(
          parseExifDateTimeFormat("2024:05:11 19:43:29", "+09:00").toInstant == Instant.parse("2024-05-11T10:43:29Z")
        )
      ),
      test("shootDateTime can be extracted")(
        for {
          metadata1      <- from(readDrewMetadata(dataset1Example1))
          shootDateTime1 <- from(extractShootDateTime(dataset1Example1)(metadata1))
        } yield assertTrue(
          shootDateTime1.toString == "2022-07-19T10:15:25Z"
        )
      ),
      test("shootDateTime keeps the exif sub-seconds, to the millisecond")(
        for {
          metadata2      <- from(readDrewMetadata(dataset1Example2))
          shootDateTime2 <- from(extractShootDateTime(dataset1Example2)(metadata2))
        } yield assertTrue(
          shootDateTime2.offsetDateTime.toInstant == Instant.parse("2023-07-17T13:04:11.442Z")
        )
      ),
      test("exif sub-seconds are parsed as a fraction of the second")(
        assertTrue(
          parseExifSubSecondMillis("93").contains(930),
          parseExifSubSecondMillis("5").contains(500),
          parseExifSubSecondMillis("090").contains(90),
          parseExifSubSecondMillis("4421").contains(442),
          parseExifSubSecondMillis(" 08 ").contains(80),
          parseExifSubSecondMillis("").isEmpty,
          parseExifSubSecondMillis("1a").isEmpty
        )
      ),
      test("camera name can be extracted")(
        for {
          metadata      <- from(readDrewMetadata(dataset1Example1))
          shootDateTime <- from(extractCameraName(metadata))
        } yield assertTrue(
          shootDateTime.text.contains("Canon")
        )
      ),
      test("geographic location can be extracted")(
        for {
          metadata1 <- from(readDrewMetadata(dataset1Example1))
          metadata2 <- from(readDrewMetadata(dataset1Example2))
          geoloc1   <- from(extractLocation(metadata1))
          geoloc2   <- from(extractLocation(metadata2))
        } yield assertTrue(
          geoloc1.latitude.doubleValue == 48.264875d,
          geoloc1.longitude.doubleValue == -1.666195d,
          geoloc1.altitude.contains(53.8d),
          geoloc2.latitude.doubleValue == 45.3453827d,
          geoloc2.longitude.doubleValue == 6.617216499722223d,
          geoloc2.altitude.contains(2081.0d)
        )
      ),
      test("dimension can be extracted")(
        for {
          metadata  <- from(readDrewMetadata(dataset1Example1))
          dimension <- from(extractDimension(metadata))
        } yield assertTrue(
          dimension.width == Width(1333),
          dimension.height == Height(2000)
        )
      ),
      test("orientation can be extracted")(
        for {
          metadata    <- from(readDrewMetadata(dataset1Example1))
          orientation <- from(extractOrientation(metadata))
        } yield assertTrue(
          orientation.code == 1,
          orientation.description == "Horizontal (normal)"
        )
      ),
      test("aperture can be extracted")(
        for {
          metadata <- from(readDrewMetadata(dataset1Example1))
          aperture <- from(extractAperture(metadata))
        } yield assertTrue(
          aperture.sexy == "F4.0"
        )
      ),
      test("exposureTime can be extracted")(
        for {
          metadata     <- from(readDrewMetadata(dataset1Example1))
          exposureTime <- from(extractExposureTime(metadata))
        } yield assertTrue(
          exposureTime.sexy == "1/100 s"
        )
      ),
      test("iso can be extracted")(
        for {
          metadata <- from(readDrewMetadata(dataset1Example1))
          iso      <- from(extractISO(metadata))
        } yield assertTrue(
          iso.selected == 100
        )
      ),
      test("focalLength can be extracted")(
        for {
          metadata    <- from(readDrewMetadata(dataset1Example1))
          focalLength <- from(extractFocalLength(metadata))
        } yield assertTrue(
          focalLength.sexy == "50.0 mm"
        )
      ),
      test("artist can be extracted")(
        for {
          metadata   <- from(readDrewMetadata(dataset1Example1))
          artistInfo <- from(extractArtistInfo(metadata))
        } yield assertTrue(
          artistInfo.artist.contains("DAVID")
        )
      ),
      test("generate original record") {
        for {
          original <- from(originalFromFile(fakeStore1, dataset1Example1))
        } yield assertTrue(
          original.fileSize == FileSize(472624L),
          original.mediaPath == dataset1Example1.path.getFileName,
          original.cameraName.exists(_.text.contains("Canon")),
          original.artistInfo.exists(_.artist.contains("DAVID"))
        )
      }
    )
}
