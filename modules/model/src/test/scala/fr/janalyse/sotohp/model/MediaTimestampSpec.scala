package fr.janalyse.sotohp.model

import zio.test.*

object MediaTimestampSpec extends ZIOSpecDefault {

  override def spec = suite("Media timestamp")(
    test("file name order is the file counter")(
      assertTrue(
        Media.fileNameOrder("3U2A3404.JPG") == 3404,
        Media.fileNameOrder("IMG_0042.JPG") == 42,
        Media.fileNameOrder("IMG_E0346.JPG") == 346,
        Media.fileNameOrder("DSC_0007(1).JPG") == 7,
        Media.fileNameOrder("20230713_204756.jpg") == 204756,
        Media.fileNameOrder("DJI_20250530170816_0004_D.JPG") == 4,
        Media.fileNameOrder("P1044459.JPG") == 44459,
        Media.fileNameOrder("P1234567.JPG") == 234567,
        Media.fileNameOrder("holidays.jpg") == 0,
        Media.fileNameOrder("2024") == 2024
      )
    ),
    test("photos of the same second follow their file names")(
      assertTrue(
        Media.fileNameOrder("3U2A3403.JPG") < Media.fileNameOrder("3U2A3404.JPG"),
        Media.fileNameOrder("IMG_0999.JPG") < Media.fileNameOrder("IMG_1000.JPG")
      )
    )
  )
}
