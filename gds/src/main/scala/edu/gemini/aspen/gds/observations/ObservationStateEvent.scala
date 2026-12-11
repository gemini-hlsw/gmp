package edu.gemini.aspen.gds.observations

import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }

sealed trait ObservationStateEvent

object ObservationStateEvent {
  final case class Start(dataLabel: DataLabel) extends ObservationStateEvent
  final case class Stop(dataLabel: DataLabel) extends ObservationStateEvent
  final case class Abort(dataLabel: DataLabel) extends ObservationStateEvent
  final case class Delete(dataLabel: DataLabel) extends ObservationStateEvent
  final case class AddObservationEvent(file: FileId, obsEvent: ObservationEvent)
      extends ObservationStateEvent
  final case class AddKeyword(dataLabel: DataLabel, keyword: CollectedKeyword)
      extends ObservationStateEvent
  final case class AddFileKeyword(file: FileId, keyword: CollectedKeyword)
      extends ObservationStateEvent
  final case class CollectKeywords(file: FileId, obsEvent: ObservationEvent)
      extends ObservationStateEvent
  // used by ObservationFSM to step through the observation completion.
  final case class Step(file: FileId) extends ObservationStateEvent
  final case class Complete(file: FileId) extends ObservationStateEvent
  final case class FileDone(file: FileId) extends ObservationStateEvent
  case object PurgeStale extends ObservationStateEvent
}
