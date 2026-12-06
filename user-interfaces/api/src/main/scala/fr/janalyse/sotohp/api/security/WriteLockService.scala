package fr.janalyse.sotohp.api.security

import fr.janalyse.sotohp.api.WriteLockConfig
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The second lock of the write operations : on top of the authentication, a browser or a script must be unlocked with
  * a PIN code, for a fixed time, before any POST, PUT or DELETE of the API is accepted.
  *
  * An unlock gives a token, `<payload>.<signature>` : the payload names the user it was given to and when it expires,
  * the signature is an HMAC-SHA256 of it with a random key kept in a file of the server. Nothing is remembered between
  * the requests, a token is checked on its own. Guessing the PIN code is slowed down (a wrong one is answered after a
  * second) and stopped (after `maxFailures` wrong ones in a row, nobody can unlock for `lockoutMinutes`).
  */
trait WriteLockService {

  /** False without a PIN code : writes are not locked. */
  def enabled: Boolean

  /** A new token for this user, valid for the configured time, or why it was refused. */
  def unlock(pin: String, subject: String): IO[WriteLockIssue, WriteLockToken]

  /** When the token expires, if it is right, still valid and given to this user. */
  def check(token: String, subject: String): UIO[Option[Instant]]
}

case class WriteLockToken(token: String, expiresAt: Instant, ttl: Duration)

sealed trait WriteLockIssue
case object WrongPin                                extends WriteLockIssue
case class TooManyAttempts(until: Instant)          extends WriteLockIssue
case object WriteLockDisabled                       extends WriteLockIssue

object WriteLockService {

  val CookieName = "sotohp-unlock"
  val HeaderName = "X-Sotohp-Unlock"

  val live: ZLayer[WriteLockConfig, Throwable, WriteLockService] =
    ZLayer.fromZIO {
      for {
        config   <- ZIO.service[WriteLockConfig]
        pin       = config.pin.map(_.trim).filter(_.nonEmpty)
        key      <- ZIO.foreach(pin)(_ => loadOrCreateKey(Path.of(config.secretFile)))
        failures <- Ref.make(Failures(0, None))
        _        <- pin match {
                      case None    => ZIO.logWarning("No write PIN code (PHOTOS_WRITE_PIN) : the write operations are not locked")
                      case Some(_) => ZIO.logInfo(s"Write operations locked by a PIN code, unlocks last ${config.tokenTtlHours} hours")
                    }
      } yield (pin, key) match {
        case (Some(pin), Some(key)) => LiveWriteLockService(config, pin, key, failures)
        case _                      => DisabledWriteLockService
      }
    }

  /** The signing key, 32 random bytes, created on first start, readable by the service user only. */
  private def loadOrCreateKey(file: Path): Task[Array[Byte]] =
    ZIO.attemptBlocking {
      if (Files.exists(file)) Base64.getDecoder.decode(Files.readString(file, UTF_8).trim)
      else {
        val key = new Array[Byte](32)
        SecureRandom().nextBytes(key)
        Option(file.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
        Files.writeString(file, Base64.getEncoder.encodeToString(key), UTF_8)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        key
      }
    }

  private[security] case class Failures(count: Int, lockedUntil: Option[Instant])
}

private object DisabledWriteLockService extends WriteLockService {
  def enabled                                                                        = false
  def unlock(pin: String, subject: String): IO[WriteLockIssue, WriteLockToken]       = ZIO.fail(WriteLockDisabled)
  def check(token: String, subject: String): UIO[Option[Instant]]                    = ZIO.none
}

private class LiveWriteLockService(
  config: WriteLockConfig,
  pin: String,
  key: Array[Byte],
  failures: Ref[WriteLockService.Failures]
) extends WriteLockService {
  import WriteLockService.Failures

  def enabled = true

  private val encoder = Base64.getUrlEncoder.withoutPadding()
  private val decoder = Base64.getUrlDecoder

  private def sign(payload: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    encoder.encodeToString(mac.doFinal(payload.getBytes(UTF_8)))
  }

  private def same(a: String, b: String): Boolean = MessageDigest.isEqual(a.getBytes(UTF_8), b.getBytes(UTF_8))

  def unlock(asked: String, subject: String): IO[WriteLockIssue, WriteLockToken] =
    for {
      now   <- Clock.instant
      state <- failures.get
      _     <- ZIO.foreachDiscard(state.lockedUntil.filter(_.isAfter(now)))(until => ZIO.fail(TooManyAttempts(until)))
      _     <- ZIO.unless(same(asked.trim, pin)) {
                 val count       = state.count + 1
                 val lockedUntil = Option.when(count >= config.maxFailures)(now.plusSeconds(config.lockoutMinutes * 60L))
                 failures.set(Failures(if (lockedUntil.isDefined) 0 else count, lockedUntil)) *>
                   ZIO.logWarning(s"Wrong write PIN code ($count in a row)") *>
                   ZIO.foreachDiscard(lockedUntil)(until => ZIO.logWarning(s"Write unlocks refused until $until")) *>
                   ZIO.sleep(1.second) *>
                   ZIO.fail(lockedUntil.map(TooManyAttempts.apply).getOrElse(WrongPin))
               }
      _     <- failures.set(Failures(0, None))
      ttl    = config.tokenTtlHours.hours
      expiry = now.plusSeconds(ttl.toSeconds)
      payload = encoder.encodeToString(s"v1|${expiry.getEpochSecond}|$subject".getBytes(UTF_8))
      _     <- ZIO.logInfo(s"Writes unlocked until $expiry for $subject")
    } yield WriteLockToken(s"$payload.${sign(payload)}", expiry, ttl)

  def check(token: String, subject: String): UIO[Option[Instant]] =
    Clock.instant.map { now =>
      token.split('.') match {
        case Array(payload, signature) if same(signature, sign(payload)) =>
          scala.util.Try(new String(decoder.decode(payload), UTF_8).split("\\|", 3)).toOption.collect {
            case Array("v1", expiry, owner) if owner == subject && expiry.toLongOption.exists(_ > now.getEpochSecond) =>
              Instant.ofEpochSecond(expiry.toLong)
          }
        case _                                                            => None
      }
    }
}
