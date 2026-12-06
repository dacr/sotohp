package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.media.imaging.BasicImaging
import fr.janalyse.sotohp.model.*

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream

// A portfolio asset as sotohp shows it: its photo cropped to the asset selected box, turned the way
// the user wants it seen. Shared by the portfolio thumbnails and the erahs album pictures.
//
// The crop box is relative (0..1) to the photo turned upright by its EXIF orientation (the frame
// of the normalized rendition, the one the crop editor shows), while the user's orientation
// override is applied on top of it, after the crop (see frontend lib/orientation.ts).
object AssetImaging {

  def degreesOf(orientation: Option[Orientation]): Int = orientation.map(_.rotationDegrees).getOrElse(0)

  /** What the user's orientation override adds to the EXIF one, in degrees, 0 when none. */
  def extraRotationDegrees(media: Media): Int =
    ((degreesOf(media.orientation.orElse(media.original.orientation)) - degreesOf(media.original.orientation)) % 360 + 360) % 360

  def validBox(box: Option[BoundingBox]): Option[BoundingBox] =
    box.filter(b => b.width.value > 0d && b.height.value > 0d)

  /** Stable text of a crop box, identifying it in cache keys and in the keys of the pictures published to erahs.
    *
    * Always with a decimal point, whatever the locale of the system : formatted with the default locale, a French one
    * gave decimal commas, so that the same box got another signature once run with another locale, and every cropped
    * picture of the erahs albums was taken for a new one, uploaded again.
    */
  def boxSignature(box: Option[BoundingBox]): String =
    validBox(box)
      .map(b => Seq(b.x.value, b.y.value, b.width.value, b.height.value).map(v => String.format(java.util.Locale.ROOT, "%.5f", v)).mkString(","))
      .getOrElse("full")

  /** A key made by [[boxSignature]] in the decimal-point form, those of the French locale (decimal commas,
    * `id:0,12345,0,00000,0,50000,0,25000`) included : its 8 parts are the 4 numbers.
    */
  def normalizedAssetKey(key: String): String =
    key.split(":", 2) match {
      case Array(id, signature) =>
        val parts = signature.split(",")
        if (parts.length == 8) s"$id:${parts.grouped(2).map(_.mkString(".")).mkString(",")}"
        else key
      case _                    => key
    }

  def crop(upright: BufferedImage, box: Option[BoundingBox]): BufferedImage =
    validBox(box) match {
      case None    => upright
      case Some(b) =>
        val x = (b.x.value * upright.getWidth).round.toInt.max(0).min(upright.getWidth - 1)
        val y = (b.y.value * upright.getHeight).round.toInt.max(0).min(upright.getHeight - 1)
        val w = (b.width.value * upright.getWidth).round.toInt.max(1).min(upright.getWidth - x)
        val h = (b.height.value * upright.getHeight).round.toInt.max(1).min(upright.getHeight - y)
        upright.getSubimage(x, y, w, h)
    }

  /** Crops an upright image, applies the extra rotation, scales it down when wider than `maxWidth` x `maxHeight`. */
  def render(upright: BufferedImage, box: Option[BoundingBox], extraDegrees: Int, maxWidth: Int, maxHeight: Int): BufferedImage = {
    val turned = BasicImaging.rotate(crop(upright, box), extraDegrees.toDouble)
    if (turned.getWidth <= maxWidth && turned.getHeight <= maxHeight) turned
    else BasicImaging.resize(turned, maxWidth, maxHeight)
  }

  def toJpeg(image: BufferedImage, quality: Float): Array[Byte] = {
    val rgb    =
      if (image.getType == BufferedImage.TYPE_INT_RGB) image
      else {
        val converted = BufferedImage(image.getWidth, image.getHeight, BufferedImage.TYPE_INT_RGB)
        val graphics  = converted.createGraphics
        try { graphics.drawImage(image, 0, 0, java.awt.Color.WHITE, null); converted }
        finally graphics.dispose()
      }
    val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
    val params = writer.getDefaultWriteParam
    params.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT)
    params.setCompressionQuality(quality)
    val bytes  = ByteArrayOutputStream()
    val output = javax.imageio.ImageIO.createImageOutputStream(bytes)
    try {
      writer.setOutput(output)
      writer.write(null, javax.imageio.IIOImage(rgb, null, null), params)
    } finally {
      writer.dispose()
      output.close()
    }
    bytes.toByteArray
  }
}
