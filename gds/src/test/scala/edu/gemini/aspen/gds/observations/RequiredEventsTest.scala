package edu.gemini.aspen.gds.observations

import edu.gemini.aspen.gds.configuration.ObservationConfig
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.observations.ObservationHarness.RetryWindow
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import edu.gemini.aspen.giapi.data.ObservationEvent._
import org.junit.Assert._
import org.junit.Test
import scala.concurrent.duration._

class RequiredEventsTest {
  private val label            = new DataLabel("S20250603S0001")
  private val file             = FileId(label, label.getName)
  private val instrumentEvents =
    List(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_DSET_WRITE, OBS_END_DSET_WRITE)
  private val collected        = (EXT_START_OBS :: instrumentEvents).map(e => s"EPICS ${e.name}").sorted

  private def openAndWriteWithoutClose(required: Set[ObservationEvent]): (FiniteDuration, Vector[Write]) =
    ObservationHarness.run(ObservationHarness.Config.copy(requiredEvents = required)) { h =>
      for {
        _      <- h.send(Start(label))
        _      <- h.sendAll(instrumentEvents.init.map(AddObservationEvent(file, _)))
        endAt  <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (endAt, writes)
    }

  @Test
  def listWithoutExtEndObsWritesAtEndDsetWriteWithoutClose(): Unit = {
    val (endAt, writes) = openAndWriteWithoutClose(instrumentEvents.toSet)
    assertEquals(Vector(Write(endAt, label.getName, collected)), writes)
  }

  @Test
  def defaultListWithoutCloseWritesAfterTheRetryWindow(): Unit = {
    val (endAt, writes) = openAndWriteWithoutClose(ObservationConfig.DefaultRequiredEvents)
    assertEquals(Vector(Write(endAt + RetryWindow, label.getName, collected)), writes)
  }
}
