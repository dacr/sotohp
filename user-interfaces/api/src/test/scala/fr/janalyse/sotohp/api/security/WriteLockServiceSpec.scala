package fr.janalyse.sotohp.api.security

import fr.janalyse.sotohp.api.WriteLockConfig
import zio.*
import zio.test.*

import java.nio.file.{Files, Path}

object WriteLockServiceSpec extends ZIOSpecDefault {

  def directory: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("sotohp-write-lock")))(dir =>
      ZIO.attemptBlocking(Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))).orDie
    )

  def configIn(dir: Path, enabled: Boolean = true) =
    WriteLockConfig(enabled = enabled, tokenTtlHours = 12, maxFailures = 3, lockoutMinutes = 15, attemptsPerMinute = 10, stateFile = dir.resolve("lock.json").toString)

  def lockWith(config: WriteLockConfig): ZIO[Scope, Throwable, WriteLockService] =
    WriteLockService.live.build.provideSome[Scope](ZLayer.succeed(config)).map(_.get)

  def lock(enabled: Boolean = true): ZIO[Scope, Throwable, WriteLockService] = directory.flatMap(dir => lockWith(configIn(dir, enabled)))

  // the wrong PIN codes are answered after a second : the clock is moved forward for them
  def unlockWrong(lock: WriteLockService, subject: String = "alice"): UIO[Exit[WriteLockIssue, WriteLockToken]] =
    for {
      fiber  <- lock.unlock("9999", subject).exit.fork
      _      <- TestClock.adjust(1.second)
      result <- fiber.join
    } yield result

  def tooMany(exit: Exit[WriteLockIssue, WriteLockToken]): Boolean = exit match {
    case Exit.Failure(cause) => cause.failureOption.exists { case PinIssue(TooManyAttempts(_)) => true; case _ => false }
    case _                   => false
  }

  override def spec = suite("WriteLockServiceSpec")(
    test("disabled, writes are not locked") {
      for {
        lock   <- lock(enabled = false)
        unlock <- lock.unlock("0000", "alice").exit
      } yield assertTrue(!lock.enabled, unlock == Exit.fail(WriteLockDisabled))
    },
    test("the PIN code is 0000 at first start, and gives a token for the user it was given to only") {
      for {
        lock      <- lock()
        isDefault <- lock.isDefaultPin
        granted   <- lock.unlock(" 0000 ", "alice")
        forAlice  <- lock.check(granted.token, "alice")
        forBob    <- lock.check(granted.token, "bob")
      } yield assertTrue(lock.enabled, isDefault, forAlice.contains(granted.expiresAt), forBob.isEmpty, granted.ttl == 12.hours)
    },
    test("a token stops working once expired") {
      for {
        lock    <- lock()
        granted <- lock.unlock("0000", "alice")
        _       <- TestClock.adjust(11.hours)
        before  <- lock.check(granted.token, "alice")
        _       <- TestClock.adjust(2.hours)
        after   <- lock.check(granted.token, "alice")
      } yield assertTrue(before.isDefined, after.isEmpty)
    },
    test("a changed token is refused") {
      for {
        lock     <- lock()
        granted  <- lock.unlock("0000", "alice")
        Array(_, signature) = granted.token.split('.'): @unchecked
        forged    = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString("v1|99999999999|alice".getBytes)
        tampered <- lock.check(s"$forged.$signature", "alice")
        garbage  <- lock.check("not-a-token", "alice")
      } yield assertTrue(tampered.isEmpty, garbage.isEmpty)
    },
    test("changing the PIN code ends the other unlocks and keeps the one of its author") {
      for {
        lock      <- lock()
        bobs      <- lock.unlock("0000", "bob")
        alices    <- lock.changePin("0000", "271828", "alice")
        bobAfter  <- lock.check(bobs.token, "bob")
        alice     <- lock.check(alices.token, "alice")
        isDefault <- lock.isDefaultPin
        newPin    <- lock.unlock("271828", "bob").exit
      } yield assertTrue(bobAfter.isEmpty, alice.isDefined, !isDefault, newPin.isSuccess)
    },
    test("too many wrong PIN codes in a row stop every unlock for a while") {
      for {
        lock   <- lock()
        first  <- unlockWrong(lock)
        second <- unlockWrong(lock)
        third  <- unlockWrong(lock)
        right  <- lock.unlock("0000", "alice").exit
        _      <- TestClock.adjust(16.minutes)
        later  <- lock.unlock("0000", "alice").exit
      } yield assertTrue(first == Exit.fail(PinIssue(WrongPin)), second == Exit.fail(PinIssue(WrongPin)), tooMany(third), tooMany(right), later.isSuccess)
    },
    test("the PIN code and the key are kept : a token survives a restart, the former key file is removed") {
      for {
        dir     <- directory
        former   = dir.resolve("sotohp-write-lock.secret")
        _       <- ZIO.attemptBlocking(Files.writeString(former, "former key"))
        first   <- lockWith(configIn(dir))
        _       <- first.changePin("0000", "271828", "alice")
        granted <- first.unlock("271828", "alice")
        second  <- lockWith(configIn(dir))
        checked <- second.check(granted.token, "alice")
        gone    <- ZIO.attemptBlocking(!Files.exists(former))
      } yield assertTrue(checked.isDefined, gone)
    }
  )
}
