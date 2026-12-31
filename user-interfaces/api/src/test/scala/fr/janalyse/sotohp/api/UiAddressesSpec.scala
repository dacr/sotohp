package fr.janalyse.sotohp.api

import sttp.model.QueryParams
import zio.test.*

object UiAddressesSpec extends ZIOSpecDefault {
  def spec = suite("user interfaces addresses")(
    test("what was under /app is at the root") {
      assertTrue(
        ApiApp.formerWebAppTarget(Nil, QueryParams()) == "/",
        ApiApp.formerWebAppTarget(List(""), QueryParams()) == "/",
        ApiApp.formerWebAppTarget(List("photo", "gAAA_b-c"), QueryParams()) == "/photo/gAAA_b-c",
        ApiApp.formerWebAppTarget(List("search"), QueryParams.fromSeq(Seq("q" -> "chat noir"))) == "/search?q=chat+noir"
      )
    },
    test("never leads to another site") {
      assertTrue(
        ApiApp.formerWebAppTarget(List("", "example.org"), QueryParams()) == "/example.org",
        !ApiApp.formerWebAppTarget(List("\\example.org"), QueryParams()).contains("\\"),
        !ApiApp.formerWebAppTarget(List("/example.org"), QueryParams()).startsWith("//"),
        !ApiApp.formerWebAppTarget(List("a\r\nb"), QueryParams()).exists(_.isControl)
      )
    },
    test("only the hashed assets are kept for good by the browsers") {
      val forGood = List("/assets/index-Dk3.js", "/old/_next/static/chunks/a.js")
      val asked   = List("/", "/photo/k", "/service-worker.js", "/old/", "/old/mosaic/", "/old/service-worker.js")
      assertTrue(
        forGood.forall(ApiApp.uiCacheControlFor(_).exists(_.contains("immutable"))),
        asked.forall(ApiApp.uiCacheControlFor(_).contains("no-cache")),
        ApiApp.uiCacheControlFor("/api/medias").isEmpty
      )
    }
  )
}
