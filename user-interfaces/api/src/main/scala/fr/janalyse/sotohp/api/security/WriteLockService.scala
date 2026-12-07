package fr.janalyse.sotohp.api.security

import fr.janalyse.sotohp.api.WriteLockConfig
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Base64

/** The second lock of the write operations : on top of the authentication, a browser or a script must be unlocked with
  * the PIN code, for a fixed time, before any POST, PUT or DELETE of the API is accepted.
  *
  * The PIN code is kept hashed with the key signing the unlocks (security/PinCode) : `0000` at first start, changed
  * from the user interface, the attempts limited. An unlock gives a token, `<payload>.<signature>` : the payload names
  * the user it was given to and when it expires, the signature is made with the key of the PIN code. Nothing is
  * remembered between the requests, a token is checked on its own. Changing the PIN code renews the key : every unlock
  * given before ends.
  */
trait WriteLockService {

  /** False when disabled by the configuration : writes are not locked. */
  def enabled: Boolean

  /** The PIN code is still the initial `0000`. */
  def isDefaultPin: UIO[Boolean]

  /** A new token for this user, valid for the configured time, or why it was refused. */
  def unlock(pin: String, subject: String): IO[WriteLockIssue, WriteLockToken]

  /** A new PIN code given the current one : the other unlocks end, this user gets a new one. */
  def changePin(current: String, next: String, subject: String): IO[WriteLockIssue, WriteLockToken]

  /** When the token expires, if it is right, still valid and given to this user. */
  def check(token: String, subject: String): UIO[Option[Instant]]
}

case class WriteLockToken(token: String, expiresAt: Instant, ttl: Duration)

sealed trait WriteLockIssue
case class PinIssue(refused: PinRefused) extends WriteLockIssue
case object WriteLockDisabled           extends WriteLockIssue

object WriteLockService {

  val CookieName = "sotohp-unlock"
  val HeaderName = "X-Sotohp-Unlock"

  val live: ZLayer[WriteLockConfig, Throwable, WriteLockService] =
    ZLayer.fromZIO {
      for {
        config <- ZIO.service[WriteLockConfig]
        lock   <-
          if (!config.enabled) ZIO.logWarning("Write lock disabled (PHOTOS_WRITE_LOCK_ENABLED) : the write operations are not locked").as(DisabledWriteLockService)
          else
            for {
              pin <- PinCode.make(Path.of(config.stateFile), PinLimits(config.maxFailures, config.lockoutMinutes, config.attemptsPerMinute))
              _   <- forgetFormerKey(Path.of(config.stateFile))
              _   <- ZIO.logInfo(s"Write operations locked by the PIN code, unlocks last ${config.tokenTtlHours} hours")
            } yield LiveWriteLockService(config, pin)
      } yield lock
    }

  /** The signing key of the former versions, whose PIN code came from the configuration : replaced by the state file. */
  private def forgetFormerKey(stateFile: Path): UIO[Unit] = {
    val former = stateFile.resolveSibling("sotohp-write-lock.secret")
    ZIO.attemptBlocking(Files.deleteIfExists(former)).flatMap(ZIO.when(_)(ZIO.logInfo(s"Former write lock key $former removed"))).ignore
  }
}

private object DisabledWriteLockService extends WriteLockService {
  def enabled                                                                              = false
  def isDefaultPin: UIO[Boolean]                                                           = ZIO.succeed(false)
  def unlock(pin: String, subject: String): IO[WriteLockIssue, WriteLockToken]             = ZIO.fail(WriteLockDisabled)
  def changePin(current: String, next: String, subject: String): IO[WriteLockIssue, WriteLockToken] = ZIO.fail(WriteLockDisabled)
  def check(token: String, subject: String): UIO[Option[Instant]]                          = ZIO.none
}

private class LiveWriteLockService(config: WriteLockConfig, pin: PinCode) extends WriteLockService {

  def enabled = true

  private val encoder = Base64.getUrlEncoder.withoutPadding()
  private val decoder = Base64.getUrlDecoder

  def isDefaultPin: UIO[Boolean] = pin.isDefault

  private def token(subject: String): UIO[WriteLockToken] =
    for {
      now      <- Clock.instant
      ttl       = config.tokenTtlHours.hours
      expiry    = now.plusSeconds(ttl.toSeconds)
      payload   = encoder.encodeToString(s"v1|${expiry.getEpochSecond}|$subject".getBytes(UTF_8))
      signature <- pin.sign(payload)
      _         <- ZIO.logInfo(s"Writes unlocked until $expiry for $subject")
    } yield WriteLockToken(s"$payload.$signature", expiry, ttl)

  def unlock(asked: String, subject: String): IO[WriteLockIssue, WriteLockToken] =
    pin.check(asked).mapError(PinIssue.apply) *> token(subject)

  def changePin(current: String, next: String, subject: String): IO[WriteLockIssue, WriteLockToken] =
    pin.change(current, next).mapError(PinIssue.apply) *> token(subject)

  def check(token: String, subject: String): UIO[Option[Instant]] =
    token.split('.') match {
      case Array(payload, signature) =>
        for {
          now   <- Clock.instant
          right <- pin.validSignature(payload, signature)
        } yield Option
          .when(right)(scala.util.Try(new String(decoder.decode(payload), UTF_8).split("\\|", 3)).toOption)
          .flatten
          .collect {
            case Array("v1", expiry, owner) if owner == subject && expiry.toLongOption.exists(_ > now.getEpochSecond) => Instant.ofEpochSecond(expiry.toLong)
          }
      case _                         => ZIO.none
    }
}
