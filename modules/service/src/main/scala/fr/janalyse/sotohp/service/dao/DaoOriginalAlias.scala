package fr.janalyse.sotohp.service.dao

import fr.janalyse.sotohp.model.*
import zio.lmdb.json.LMDBCodecJson
import fr.janalyse.sotohp.service.json.{*, given}
import zio.lmdb.schema.LMDBSchema

/** An original id is derived from the file path, so a moved file gets another one. When the
  * synchronization recognizes a moved file (same content as an original whose file is gone), the
  * original keeps its id - and every record attached to it - and the id of the new path becomes
  * an alias of it, keyed by that new id.
  */
case class DaoOriginalAlias(
  aliasId: OriginalId,
  originalId: OriginalId
) derives LMDBCodecJson, LMDBSchema
