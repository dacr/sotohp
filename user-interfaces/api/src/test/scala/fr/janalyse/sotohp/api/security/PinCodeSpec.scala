package fr.janalyse.sotohp.api.security

import zio.*
import zio.test.*

import java.nio.file.{Files, Path}

object PinCodeSpec extends ZIOSpecDefault {

  val limits = PinLimits(maxFailures = 3, lockoutMinutes = 15, attemptsPerMinute = 10)

  def stateFile: ZIO[Scope, Throwable, Path] =
    ZIO
      .acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("sotohp-pin")))(dir =>
        ZIO.attemptBlocking(Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))).orDie
      )
      .map(_.resolve("pin.json"))

  // a wrong PIN code is answered after a second : the clock is moved forward for it
  def wrong(pin: PinCode, attempt: String = "9999"): UIO[Exit[PinRefused, Unit]] =
    for {
      fiber  <- pin.check(attempt).exit.fork
      _      <- TestClock.adjust(1.second)
      result <- fiber.join
    } yield result

  def tooMany(exit: Exit[PinRefused, Unit]): Boolean = exit match {
    case Exit.Failure(cause) => cause.failureOption.exists(_.isInstanceOf[TooManyAttempts])
    case _                   => false
  }

  override def spec = suite("PinCodeSpec")(
    test("the PIN code is 0000 at first start, kept hashed") {
      for {
        file      <- stateFile
        pin       <- PinCode.make(file, limits)
        isDefault <- pin.isDefault
        right     <- pin.check("0000").exit
        content   <- ZIO.attemptBlocking(Files.readString(file))
      } yield assertTrue(isDefault, right.isSuccess, !content.contains("\"0000\""), !content.contains("\"pin\""), content.contains("\"hash\""))
    },
    test("a changed PIN code is kept, replaces the former one and renews the signatures") {
      for {
        file      <- stateFile
        pin       <- PinCode.make(file, limits)
        before    <- pin.sign("unhide")
        _         <- pin.change("0000", " 271828 ")
        reloaded  <- PinCode.make(file, limits)
        isDefault <- reloaded.isDefault
        newOne    <- reloaded.check("271828").exit
        oldOne    <- wrong(reloaded, "0000")
        stillOk   <- reloaded.validSignature("unhide", before)
        after     <- reloaded.sign("unhide")
        afterOk   <- reloaded.validSignature("unhide", after)
      } yield assertTrue(!isDefault, newOne.isSuccess, oldOne == Exit.fail(WrongPin), !stillOk, afterOk)
    },
    test("changing the PIN code needs the current one, and a long enough new one") {
      for {
        file     <- stateFile
        pin      <- PinCode.make(file, limits)
        fiber    <- pin.change("1111", "271828").exit.fork
        _        <- TestClock.adjust(1.second)
        withBad  <- fiber.join
        tooShort <- pin.change("0000", "12").exit
        same     <- pin.check("0000").exit
      } yield assertTrue(withBad == Exit.fail(WrongPin), tooShort == Exit.fail(InvalidNewPin("The PIN code needs 4 to 32 characters")), same.isSuccess)
    },
    test("too many wrong PIN codes in a row refuse every attempt for a while") {
      for {
        file   <- stateFile
        pin    <- PinCode.make(file, limits)
        first  <- wrong(pin)
        second <- wrong(pin)
        third  <- wrong(pin)
        right  <- pin.check("0000").exit
        _      <- TestClock.adjust(16.minutes)
        later  <- pin.check("0000").exit
      } yield assertTrue(first == Exit.fail(WrongPin), second == Exit.fail(WrongPin), tooMany(third), tooMany(right), later.isSuccess)
    },
    test("the attempts are limited per minute, right or wrong") {
      for {
        file    <- stateFile
        pin     <- PinCode.make(file, limits.copy(attemptsPerMinute = 3))
        results <- ZIO.foreach(1 to 4)(_ => pin.check("0000").exit)
        _       <- TestClock.adjust(61.seconds)
        later   <- pin.check("0000").exit
      } yield assertTrue(results.take(3).forall(_.isSuccess), tooMany(results(3)), later.isSuccess)
    }
  )
}
