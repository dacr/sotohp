package fr.janalyse.sotohp.service

import zio.test.*

import java.nio.file.Path

object MediaServiceCachePathTest extends ZIOSpecDefault {

  private val cache = Path.of("/var/lib/sotohp/cache")

  override def spec = suite("Cached file paths")(
    test("a normalized photo stored under a former cache directory is read from the current one") {
      val stored = Path.of("/home/dcr/sotohp/beefbeef-cafe-babe-cafe-beefbeefbeef/originals-cache/00005c0f-5057-531a-8c4a-af2cdc68433e/normalized.jpg")
      assertTrue(
        MediaServiceLive.rebaseCachePath(cache, stored) ==
          Path.of("/var/lib/sotohp/cache/beefbeef-cafe-babe-cafe-beefbeefbeef/originals-cache/00005c0f-5057-531a-8c4a-af2cdc68433e/normalized.jpg")
      )
    },
    test("a face stored under a former cache directory is read from the current one") {
      val stored = Path.of("/home/dcr/sotohp/beefbeef-cafe-babe-cafe-beefbeefbeef/faces-cache/000EKDK7ZGY4T6Z0RC4QQBHEFV.jpg")
      assertTrue(
        MediaServiceLive.rebaseCachePath(cache, stored) ==
          Path.of("/var/lib/sotohp/cache/beefbeef-cafe-babe-cafe-beefbeefbeef/faces-cache/000EKDK7ZGY4T6Z0RC4QQBHEFV.jpg")
      )
    },
    test("a path already under the cache directory is unchanged, a relative cache directory works too") {
      val current  = Path.of("/var/lib/sotohp/cache/store/faces-cache/face.jpg")
      val relative = Path.of(".sotohp/store/originals-cache/original/normalized.jpg")
      assertTrue(
        MediaServiceLive.rebaseCachePath(cache, current) == current,
        MediaServiceLive.rebaseCachePath(Path.of(".sotohp"), relative) == relative
      )
    },
    test("a path outside of any cache layout is unchanged") {
      val other = Path.of("/data/ALBUMS/photo.jpg")
      assertTrue(MediaServiceLive.rebaseCachePath(cache, other) == other)
    }
  )
}
