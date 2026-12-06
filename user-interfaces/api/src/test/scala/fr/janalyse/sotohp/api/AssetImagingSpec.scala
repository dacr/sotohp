package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.model.*
import zio.*
import zio.test.*

import java.util.Locale

object AssetImagingSpec extends ZIOSpecDefault {

  val box = Some(BoundingBox(x = XAxis(0.123456d), y = YAxis(0d), width = BoxWidth(0.5d), height = BoxHeight(0.25d)))

  def withDefaultLocale[A](locale: Locale)(code: => A): A = {
    val previous = Locale.getDefault
    Locale.setDefault(locale)
    try code
    finally Locale.setDefault(previous)
  }

  override def spec = suite("AssetImagingSpec")(
    test("a box signature does not depend on the locale of the system") {
      val french  = withDefaultLocale(Locale.FRANCE)(AssetImaging.boxSignature(box))
      val english = withDefaultLocale(Locale.US)(AssetImaging.boxSignature(box))
      assertTrue(french == "0.12346,0.00000,0.50000,0.25000", english == french)
    },
    test("a key stored with the decimal commas of a French locale is read in the decimal-point form") {
      val id = "94bfcce7-2903-5072-b950-1e356b0fe23a"
      assertTrue(
        AssetImaging.normalizedAssetKey(s"$id:0,12346,0,00000,0,50000,0,25000") == s"$id:0.12346,0.00000,0.50000,0.25000",
        AssetImaging.normalizedAssetKey(s"$id:0.12346,0.00000,0.50000,0.25000") == s"$id:0.12346,0.00000,0.50000,0.25000",
        AssetImaging.normalizedAssetKey(id) == id
      )
    }
  )
}
