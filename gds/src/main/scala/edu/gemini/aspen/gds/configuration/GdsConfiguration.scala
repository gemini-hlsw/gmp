package edu.gemini.aspen.gds.configuration

import fs2.io.file.Path
import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import edu.gemini.aspen.giapi.data.ObservationEvent
import edu.gemini.aspen.giapi.data.ObservationEvent._
import scala.concurrent.duration._

final case class ObservationConfig(
  cleanupRate:    FiniteDuration,
  lifespan:       FiniteDuration,
  eventRetries:   RetryConfig,
  requiredEvents: Set[ObservationEvent]
)

object ObservationConfig {
  val DefaultRequiredEvents: Set[ObservationEvent] =
    ObservationEvent.values.toSet -- Set(EXT_START_OBS, OBS_START_READOUT, OBS_END_READOUT)
}

final case class SetOwnerConfig(owner: String, useSudo: Boolean)
final case class SetPermissionsConfig(permissions: String, useSudo: Boolean)
final case class FitsConfig(
  sourceDir:      Path,
  destDir:        Path,
  addSuffix:      Boolean,
  setOwner:       Option[SetOwnerConfig],
  setPermissions: Option[SetPermissionsConfig],
  deleteOriginal: Boolean
)

final case class RetryConfig(retries: Int, sleep: FiniteDuration)
final case class GdsConfiguration(
  keywords:       List[KeywordConfigurationItem],
  observation:    ObservationConfig,
  keywordRetries: RetryConfig,
  seqexecPort:    Port,
  seqexecHost:    Host,
  fitsConfig:     FitsConfig
)
