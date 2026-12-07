package fr.janalyse.sotohp.api.protocol

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import sttp.tapir.Schema

import java.time.OffsetDateTime

/** Whether the write operations of the API can be used by this browser or script.
  *
  * @param enabled
  *   false when the server has no PIN code : writes are not locked
  * @param unlocked
  *   true when writes are accepted (always when not enabled)
  * @param expiresAt
  *   when the current unlock ends
  * @param defaultPin
  *   the PIN code is still the initial 0000 : it should be changed
  * @param token
  *   only given by an unlock, for the scripts : sent back in the X-Sotohp-Unlock header (browsers use the cookie)
  */
case class ApiWriteLock(
  enabled: Boolean,
  unlocked: Boolean,
  expiresAt: Option[OffsetDateTime],
  defaultPin: Boolean = false,
  token: Option[String] = None
)

object ApiWriteLock {
  given JsonValueCodec[ApiWriteLock] = JsonCodecMaker.make
  given Schema[ApiWriteLock]         = Schema.derived[ApiWriteLock].name(Schema.SName("WriteLock"))
}

case class ApiUnlock(pin: String)

object ApiUnlock {
  given JsonValueCodec[ApiUnlock] = JsonCodecMaker.make
  given Schema[ApiUnlock]         = Schema.derived[ApiUnlock].name(Schema.SName("Unlock"))
}

/** A new PIN code, given the current one */
case class ApiPinChange(current: String, next: String)

object ApiPinChange {
  given JsonValueCodec[ApiPinChange] = JsonCodecMaker.make
  given Schema[ApiPinChange]         = Schema.derived[ApiPinChange].name(Schema.SName("PinChange"))
}
