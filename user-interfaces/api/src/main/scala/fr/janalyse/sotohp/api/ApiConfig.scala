package fr.janalyse.sotohp.api

import fr.janalyse.sotohp.core.ConfigInvalid
import zio.*
import zio.config.*
import zio.config.magnolia.*

case class AuthConfig(
  enabled: Boolean = false,
  issuer: String = "http://127.0.0.1:8081/realms/sotohp",
  clientId: String = "sotohp-web",
  jwksUrl: String = "http://127.0.0.1:8081/realms/sotohp/protocol/openid-connect/certs",
  audience: Option[String] = None,
  jwksRefreshIntervalSeconds: Int = 300
)

// Portfolio albums mirrored to erahs (https://erahs.code-examples.org/) : disabled without a token.
// The token is an erahs API token created on its /profile page with a long lifetime (erahs tokens
// otherwise die with the 4h session they come from).
case class ErahsConfig(
  url: String = "https://erahs.code-examples.org",
  token: Option[String] = None,
  maxImageSize: Int = 2560 // longest side of the uploaded photos, erahs keeps at most 2560 by default
)

// Every write operation of the API needs an unlock with the PIN code first, on top of the authentication (see
// security/WriteLockService). The PIN code is kept hashed in the state file, 0000 at first start.
case class WriteLockConfig(
  enabled: Boolean = true,
  tokenTtlHours: Int = 12,
  maxFailures: Int = 5,
  lockoutMinutes: Int = 15,
  attemptsPerMinute: Int = 10,
  stateFile: String = ".lmdb/sotohp-write-lock.json"
)

case class ApiConfig(
  listeningPort: Int,
  clientResourcesPath: String,
  auth: AuthConfig = AuthConfig(),
  erahs: ErahsConfig = ErahsConfig(),
  writeLock: WriteLockConfig = WriteLockConfig(),
  cacheMaxAgeSeconds: Int = 900
)

object ApiConfig {
  val derivedConfig =
    deriveConfig[ApiConfig]
      .mapKey(toKebabCase)
      .nested("sotohp", "web-api")

  val config =
    ZIO
      .config(derivedConfig)
      .mapError(err => ConfigInvalid("Couldn't build ApiConfig", err))
}
