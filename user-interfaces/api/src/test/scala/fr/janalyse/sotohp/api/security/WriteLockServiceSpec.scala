package fr.janalyse.sotohp.api.security

import fr.janalyse.sotohp.api.WriteLockConfig
import zio.*
import zio.test.*

import java.nio.file.Files

object WriteLockServiceSpec extends ZIOSpecDefault {

  def lockWith(pin: Option[String]): ZIO[Scope, Throwable, WriteLockService] =
    for {
      dir     <- ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("sotohp-write-lock")))(dir =>
                   ZIO.attemptBlocking(Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))).orDie
                 )
      config   = WriteLockConfig(pin = pin, tokenTtlHours = 12, maxFailures = 3, lockoutMinutes = 15, secretFile = dir.resolve("key").toString)
      service <- WriteLockService.live.build.provideSome[Scope](ZLayer.succeed(config)).map(_.get)
    } yield service

  // the wrong PIN codes are answered after a second : the clock is moved forward for them
  def unlockWrong(lock: WriteLockService, subject: String = "alice"): UIO[Exit[WriteLockIssue, WriteLockToken]] =
    for {
      fiber  <- lock.unlock("0000", subject).exit.fork
      _      <- TestClock.adjust(1.second)
      result <- fiber.join
    } yield result

  override def spec = suite("WriteLockServiceSpec")(
    test("without PIN code, writes are not locked") {
      for {
        lock   <- lockWith(None)
        unlock <- lock.unlock("1234", "alice").exit
      } yield assertTrue(!lock.enabled, unlock == Exit.fail(WriteLockDisabled))
    },
    test("the right PIN code gives a token valid for the user it was given to only") {
      for {
        lock      <- lockWith(Some("1234"))
        granted   <- lock.unlock(" 1234 ", "alice")
        forAlice  <- lock.check(granted.token, "alice")
        forBob    <- lock.check(granted.token, "bob")
      } yield assertTrue(lock.enabled, forAlice.contains(granted.expiresAt), forBob.isEmpty, granted.ttl == 12.hours)
    },
    test("a token stops working once expired") {
      for {
        lock    <- lockWith(Some("1234"))
        granted <- lock.unlock("1234", "alice")
        _       <- TestClock.adjust(11.hours)
        before  <- lock.check(granted.token, "alice")
        _       <- TestClock.adjust(2.hours)
        after   <- lock.check(granted.token, "alice")
      } yield assertTrue(before.isDefined, after.isEmpty)
    },
    test("a changed token is refused") {
      for {
        lock     <- lockWith(Some("1234"))
        granted  <- lock.unlock("1234", "alice")
        Array(payload, signature) = granted.token.split('.'): @unchecked
        forged    = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString("v1|99999999999|alice".getBytes)
        tampered <- lock.check(s"$forged.$signature", "alice")
        garbage  <- lock.check("not-a-token", "alice")
      } yield assertTrue(tampered.isEmpty, garbage.isEmpty)
    },
    test("a wrong PIN code is refused, too many of them stop every unlock for a while") {
      for {
        lock     <- lockWith(Some("1234"))
        first    <- unlockWrong(lock)
        second   <- unlockWrong(lock)
        third    <- unlockWrong(lock)
        right    <- lock.unlock("1234", "alice").exit
        _        <- TestClock.adjust(16.minutes)
        later    <- lock.unlock("1234", "alice").exit
      } yield assertTrue(
        first == Exit.fail(WrongPin),
        second == Exit.fail(WrongPin),
        third match { case Exit.Failure(cause) => cause.failureOption.exists(_.isInstanceOf[TooManyAttempts]); case _ => false },
        right match { case Exit.Failure(cause) => cause.failureOption.exists(_.isInstanceOf[TooManyAttempts]); case _ => false },
        later.isSuccess
      )
    },
    test("the signing key is kept : a token survives a restart") {
      for {
        dir     <- ZIO.attemptBlocking(Files.createTempDirectory("sotohp-write-lock"))
        config   = WriteLockConfig(pin = Some("1234"), secretFile = dir.resolve("key").toString)
        first   <- WriteLockService.live.build.provideSome[Scope](ZLayer.succeed(config)).map(_.get)
        granted <- first.unlock("1234", "alice")
        second  <- WriteLockService.live.build.provideSome[Scope](ZLayer.succeed(config)).map(_.get)
        checked <- second.check(granted.token, "alice")
      } yield assertTrue(checked.isDefined)
    }
  )
}
