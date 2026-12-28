package fr.janalyse.sotohp.api

import zio.test.*

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

object MediaTilesSpec extends ZIOSpecDefault {

  override def spec = suite("MediaTilesSpec")(
    test("a tile has the short side a square crop needs, whatever the orientation") {
      assertTrue(
        MediaTiles.tileSize(1920, 1280) == (720, 480),
        MediaTiles.tileSize(1280, 1920) == (480, 720)
      )
    },
    test("a small photo is not enlarged, the long side of a panorama is bounded") {
      assertTrue(
        MediaTiles.tileSize(320, 200) == (320, 200),
        MediaTiles.tileSize(1920, 240) == (1440, 180)
      )
    },
    test("the rendered JPEG has the expected size") {
      val jpeg   = MediaTiles.render(AssetImaging.toJpeg(BufferedImage(1920, 1280, BufferedImage.TYPE_INT_RGB), 0.9f))
      val result = ImageIO.read(ByteArrayInputStream(jpeg))
      assertTrue(result.getWidth == 720, result.getHeight == 480)
    }
  )
}
