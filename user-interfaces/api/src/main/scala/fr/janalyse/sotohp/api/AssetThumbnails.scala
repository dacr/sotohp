package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.config.CacheDataConfig
import fr.janalyse.sotohp.service.MediaService
import fr.janalyse.sotohp.media.imaging.BasicImaging
import zio.*

import java.io.ByteArrayInputStream
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import javax.imageio.ImageIO

// Portfolio tiles used to load the 1920px normalized rendition of each asset to show a few hundred
// pixels of it, cropped and turned in the browser, after two API lookups per tile. A thumbnail is
// instead rendered once from the normalized rendition, cropped and turned, small, and kept on disk
// beside it (in the originals cache, one file per crop and orientation): every later display only
// reads a small file.
object AssetThumbnails {

  /** A thumbnail covers this box: the portfolio tiles (at most ~400x160 CSS pixels) on a high density screen. */
  private val coverWidth  = 800
  private val coverHeight = 400

  private def sha1(text: String): String =
    MessageDigest.getInstance("SHA-1").digest(text.getBytes("UTF-8")).take(10).map(b => f"$b%02x").mkString

  private def cacheFile(original: Original, signature: String): IO[Throwable, Path] =
    CacheDataConfig.config.map { config =>
      Path.of(config.directory, original.store.id.asString, "originals-cache", original.id.asString, s"asset-thumbnail-${sha1(signature)}.jpg")
    }

  private def render(normalized: Array[Byte], box: Option[BoundingBox], extraDegrees: Int): Array[Byte] = {
    val upright = Option(ImageIO.read(ByteArrayInputStream(normalized))).getOrElse(throw Exception("Unreadable normalized rendition"))
    val turned  = AssetImaging.render(upright, box, extraDegrees, Int.MaxValue, Int.MaxValue)
    val factor  = (coverWidth.toDouble / turned.getWidth).max(coverHeight.toDouble / turned.getHeight)
    val scaled  =
      if (factor >= 1d) turned
      else BasicImaging.resize(turned, (turned.getWidth * factor).round.toInt.max(1), (turned.getHeight * factor).round.toInt.max(1))
    AssetImaging.toJpeg(scaled, 0.85f)
  }

  /** The JPEG thumbnail of a portfolio asset, none when the photo or its normalized rendition is unknown. */
  def thumbnail(originalId: OriginalId, box: Option[BoundingBox]): ZIO[MediaService, Throwable, Option[Array[Byte]]] =
    MediaService
      .mediaGet(originalId)
      .mapError(err => Exception(s"Couldn't get media : $err"))
      .flatMap {
        case None        => ZIO.none
        case Some(tuple) =>
          val media     = tuple.media
          val extra     = AssetImaging.extraRotationDegrees(media)
          // everything the pixels depend on, so that a crop or orientation change makes a new file
          val signature = s"${AssetImaging.boxSignature(box)}|r$extra|c${coverWidth}x$coverHeight"
          for {
            file   <- cacheFile(media.original, signature)
            cached <- ZIO.attemptBlocking(Option.when(Files.isRegularFile(file))(Files.readAllBytes(file)))
            bytes  <- cached match {
                        case Some(bytes) => ZIO.some(bytes)
                        case None        =>
                          MediaService
                            .mediaNormalizedRead(tuple.key)
                            .runCollect
                            .map(chunk => Option.when(chunk.nonEmpty)(chunk.toArray))
                            .catchAll(_ => ZIO.none) // no normalized rendition yet
                            .flatMap(ZIO.foreach(_) { normalized =>
                              ZIO.attemptBlocking {
                                val jpeg = render(normalized, box, extra)
                                // written aside then moved, so that a concurrent request never reads half a file
                                Files.createDirectories(file.getParent)
                                val temporary = Files.createTempFile(file.getParent, "asset-thumbnail", ".tmp")
                                Files.write(temporary, jpeg)
                                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                jpeg
                              }
                            })
                      }
          } yield bytes
      }
}
