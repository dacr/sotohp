package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*
import fr.janalyse.sotohp.processor.config.CacheDataConfig
import fr.janalyse.sotohp.service.MediaService
import zio.*

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.{Files, Path, StandardCopyOption}
import javax.imageio.ImageIO

// The photo grids of the web app crop each photo to a square tile. On a phone (3 device pixels per CSS pixel) such a
// tile is about 400 pixels wide, while the 256 pixels of the largest miniature only leave 170 of them on the short side
// of a 3:2 photo. A tile is rendered once from the normalized rendition, at its first request, and kept on disk beside
// it : like the miniatures it carries the EXIF orientation only, the user's own rotation stays to the browser.
object MediaTiles {

  /** The short side of a tile, the one a square crop is cut from. */
  val shortSide: Int = 480

  /** Bounds the long side of the panoramas, at the expense of their short side. */
  val longSide: Int = 1440

  private val fileName = s"tile-$shortSide.jpg"

  // scrolling through photos never seen before asks for dozens of tiles at once : they must not take every core
  private val renderings = Unsafe.unsafe { implicit unsafe => Semaphore.unsafe.make(4) }

  /** The size of the tile of an image, never larger than the image itself. */
  def tileSize(width: Int, height: Int): (Int, Int) = {
    val factor = Seq(1d, shortSide.toDouble / width.min(height), longSide.toDouble / width.max(height)).min
    ((width * factor).round.toInt.max(1), (height * factor).round.toInt.max(1))
  }

  // a bicubic resize only reads the pixels next to each target one : beyond a factor 2 it skips some, hence the halvings
  private def reduce(image: BufferedImage, width: Int, height: Int): BufferedImage =
    if (image.getWidth >= width * 2 && image.getHeight >= height * 2)
      reduce(BasicImaging.resize(image, image.getWidth / 2, image.getHeight / 2), width, height)
    else BasicImaging.resize(image, width, height)

  def render(normalized: Array[Byte]): Array[Byte] = {
    val image           = Option(ImageIO.read(ByteArrayInputStream(normalized))).getOrElse(throw Exception("Unreadable normalized rendition"))
    val (width, height) = tileSize(image.getWidth, image.getHeight)
    AssetImaging.toJpeg(if (width == image.getWidth) image else reduce(image, width, height), 0.8f)
  }

  private def renderAndStore(accessKey: MediaAccessKey, file: Path): ZIO[MediaService, Throwable, Option[Array[Byte]]] =
    MediaService
      .mediaNormalizedRead(accessKey)
      .runCollect
      .map(chunk => Option.when(chunk.nonEmpty)(chunk.toArray))
      .catchAll(_ => ZIO.none) // no normalized rendition yet
      .flatMap(ZIO.foreach(_) { normalized =>
        ZIO.attemptBlocking {
          val jpeg      = render(normalized)
          // written aside then moved, so that a concurrent request never reads half a file
          Files.createDirectories(file.getParent)
          val temporary = Files.createTempFile(file.getParent, "tile", ".tmp")
          Files.write(temporary, jpeg)
          Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
          jpeg
        }
      })

  /** The JPEG tile of a media, none when the media or its normalized rendition is unknown. */
  def tile(accessKey: MediaAccessKey): ZIO[MediaService, Throwable, Option[Array[Byte]]] =
    MediaService
      .mediaGet(accessKey)
      .mapError(err => Exception(s"Couldn't get media : $err"))
      .flatMap(ZIO.foreach(_) { tuple =>
        val original = tuple.media.original
        for {
          config <- CacheDataConfig.config
          file    = Path.of(config.directory, original.store.id.asString, "originals-cache", original.id.asString, fileName)
          read    = ZIO.attemptBlocking(Option.when(Files.isRegularFile(file))(Files.readAllBytes(file)))
          cached <- read
          bytes  <- if (cached.isDefined) ZIO.succeed(cached)
                    else // looked for again once its turn comes : the same tile may have been asked for twice
                      renderings.withPermit(read.flatMap(found => if (found.isDefined) ZIO.succeed(found) else renderAndStore(tuple.key, file)))
        } yield bytes
      })
      .map(_.flatten)
}
