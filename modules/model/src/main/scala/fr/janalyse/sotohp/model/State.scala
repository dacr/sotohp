package fr.janalyse.sotohp.model

case class State(
  originalId: OriginalId,
  originalHash: Option[OriginalHash], // lazily computed as it is a costly operation
  originalAddedOn: AddedOn,
  originalLastChecked: LastChecked,
  mediaLastSynchronized: Option[LastSynchronized],
  mediaAnalysisPending: Boolean = false // published to the search engine, the AI models still to run on it
)
