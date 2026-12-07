package fr.janalyse.sotohp.api.security

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.Base64
import javax.crypto.spec.{PBEKeySpec, SecretKeySpec}
import javax.crypto.{Mac, SecretKeyFactory}

/** Limits of the PIN code attempts.
  *
  * @param maxFailures
  *   wrong PIN codes in a row before every attempt is refused for `lockoutMinutes`
  * @param attemptsPerMinute
  *   attempts accepted in a minute, right or wrong
  */
case class PinLimits(maxFailures: Int = 5, lockoutMinutes: Int = 15, attemptsPerMinute: Int = 10)

sealed trait PinRefused { def message: String }
case object WrongPin                         extends PinRefused { val message = "Wrong PIN code" }
case class TooManyAttempts(until: Instant)   extends PinRefused { val message = s"Too many attempts, try again after $until" }
case class InvalidNewPin(message: String)    extends PinRefused

/** The PIN code of the application, kept hashed (PBKDF2-SHA256, random salt) in a state file of its data directory,
  * with a random key signing what an unlock gives (cookies, tokens). Without that file, at first start, the PIN code is
  * `0000` until changed. Changing it renews the key : everything given before stops working. Deleting the file brings
  * `0000` back, for a forgotten PIN code.
  *
  * The attempts are limited : a wrong PIN code is answered after a second, at most `attemptsPerMinute` attempts are
  * accepted in a minute, and `maxFailures` wrong ones in a row stop them all for `lockoutMinutes`.
  */
trait PinCode {

  /** The PIN code is still the initial `0000`. */
  def isDefault: UIO[Boolean]

  /** Succeeds for the right PIN code, within the limits of the attempts. */
  def check(pin: String): IO[PinRefused, Unit]

  /** A new PIN code, given the current one : what was signed before stops working. */
  def change(current: String, next: String): IO[PinRefused, Unit]

  /** The signature of a text with the current key, for the cookies and tokens given by an unlock. */
  def sign(text: String): UIO[String]

  def validSignature(text: String, signature: String): UIO[Boolean]
}

object PinCode {

  val InitialPin = "0000"

  private[security] case class State(version: Int, iterations: Int, salt: String, hash: String, key: String, isDefault: Boolean)
  private given JsonValueCodec[State] = JsonCodecMaker.make

  private[security] case class Attempts(failures: Int, lockedUntil: Option[Instant], recent: List[Instant])

  private val Iterations = 210_000
  private val random     = SecureRandom()
  private val b64        = Base64.getEncoder
  private val unb64      = Base64.getDecoder

  private def randomBytes(size: Int): Array[Byte] = { val bytes = new Array[Byte](size); random.nextBytes(bytes); bytes }

  private[security] def hash(pin: String, salt: Array[Byte], iterations: Int): Array[Byte] =
    SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(pin.toCharArray, salt, iterations, 256)).getEncoded

  private[security] def stateFor(pin: String): State = {
    val salt = randomBytes(16)
    State(1, Iterations, b64.encodeToString(salt), b64.encodeToString(hash(pin, salt, Iterations)), b64.encodeToString(randomBytes(32)), pin == InitialPin)
  }

  private def load(file: Path): Task[State] =
    ZIO.attemptBlocking(readFromArray[State](Files.readAllBytes(file)))

  /** Written aside then moved in place, readable by the service user only. */
  private def save(file: Path, state: State): Task[Unit] =
    ZIO.attemptBlocking {
      Option(file.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      val temporary = file.resolveSibling(s"${file.getFileName}.tmp")
      Files.write(temporary, writeToArray(state))
      Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"))
      Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

  def make(file: Path, limits: PinLimits): Task[PinCode] =
    for {
      exists   <- ZIO.attemptBlocking(Files.exists(file))
      state    <- if (exists) load(file) else ZIO.succeed(stateFor(InitialPin)).tap(save(file, _))
      _        <- ZIO.when(state.isDefault)(ZIO.logWarning(s"The PIN code is still $InitialPin : change it from the user interface"))
      current  <- Ref.make(state)
      attempts <- Ref.make(Attempts(0, None, Nil))
      changing <- Semaphore.make(1)
    } yield LivePinCode(file, limits, current, attempts, changing)

  def layer(file: Path, limits: PinLimits): ZLayer[Any, Throwable, PinCode] = ZLayer.fromZIO(make(file, limits))

  private class LivePinCode(file: Path, limits: PinLimits, current: Ref[State], attempts: Ref[Attempts], changing: Semaphore) extends PinCode {

    def isDefault: UIO[Boolean] = current.get.map(_.isDefault)

    private def matches(state: State, pin: String): UIO[Boolean] =
      ZIO.attemptBlocking(MessageDigest.isEqual(hash(pin.trim, unb64.decode(state.salt), state.iterations), unb64.decode(state.hash))).orDie

    /** Counts the attempt, refused when over the limits ; then the PIN code is compared. */
    def check(pin: String): IO[PinRefused, Unit] =
      for {
        now   <- Clock.instant
        _     <- attempts.modify { a =>
                   val recent = a.recent.filter(_.isAfter(now.minusSeconds(60)))
                   a.lockedUntil.filter(_.isAfter(now)) match {
                     case Some(until)                                        => (Some(TooManyAttempts(until)), a.copy(recent = recent))
                     case None if recent.size >= limits.attemptsPerMinute    => (Some(TooManyAttempts(recent.min.plusSeconds(60))), a.copy(recent = recent))
                     case None                                               => (None, a.copy(recent = now :: recent))
                   }
                 }.flatMap(ZIO.foreachDiscard(_)(ZIO.fail(_)))
        state <- current.get
        right <- matches(state, pin)
        _     <- if (right) attempts.update(_.copy(failures = 0, lockedUntil = None))
                 else
                   attempts.modify { a =>
                     val failures = a.failures + 1
                     val lockout  = Option.when(failures >= limits.maxFailures)(now.plusSeconds(limits.lockoutMinutes * 60L))
                     ((failures, lockout), a.copy(failures = if (lockout.isDefined) 0 else failures, lockedUntil = lockout.orElse(a.lockedUntil)))
                   }.flatMap { (failures, lockout) =>
                     ZIO.logWarning(s"Wrong PIN code ($failures in a row)") *>
                       ZIO.foreachDiscard(lockout)(until => ZIO.logWarning(s"PIN code attempts refused until $until")) *>
                       ZIO.sleep(1.second) *>
                       ZIO.fail(lockout.map(TooManyAttempts.apply).getOrElse(WrongPin))
                   }
      } yield ()

    def change(currentPin: String, next: String): IO[PinRefused, Unit] =
      changing.withPermit {
        for {
          _     <- check(currentPin)
          pin    = next.trim
          _     <- ZIO.when(pin.length < 4 || pin.length > 32)(ZIO.fail(InvalidNewPin("The PIN code needs 4 to 32 characters")))
          state  = stateFor(pin)
          _     <- save(file, state).orDie
          _     <- current.set(state)
          _     <- ZIO.logInfo("PIN code changed")
        } yield ()
      }

    def sign(text: String): UIO[String] =
      current.get.map { state =>
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(unb64.decode(state.key), "HmacSHA256"))
        Base64.getUrlEncoder.withoutPadding.encodeToString(mac.doFinal(text.getBytes(UTF_8)))
      }

    def validSignature(text: String, signature: String): UIO[Boolean] =
      sign(text).map(expected => MessageDigest.isEqual(expected.getBytes(UTF_8), signature.getBytes(UTF_8)))
  }
}
