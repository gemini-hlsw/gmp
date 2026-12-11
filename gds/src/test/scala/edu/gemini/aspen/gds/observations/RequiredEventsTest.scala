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

  private val withOpen = ObservationConfig.DefaultRequiredEvents + EXT_START_OBS

  private def eventsThenClose(h: ObservationHarness) =
    h.sendAll(instrumentEvents.map(AddObservationEvent(file, _))) >> h.send(Stop(label))

  @Test
  def listWithExtStartObsWaitsForOpenAndWritesWhenItArrives(): Unit = {
    val (openAt, writes) =
      ObservationHarness.run(ObservationHarness.Config.copy(requiredEvents = withOpen)) { h =>
        for {
          _      <- eventsThenClose(h)
          _      <- h.waitFor(2.seconds)
          openAt <- h.send(Start(label))
          _      <- h.waitFor(RetryWindow * 2)
          writes <- h.writes
        } yield (openAt, writes)
      }
    assertEquals(
      Vector(Write(openAt, label.getName, ("EPICS EXT_END_OBS" :: collected).sorted)),
      writes
    )
  }

  @Test
  def listWithExtStartObsWritesWithoutOpenAfterTheWait(): Unit = {
    val (writes, warnings) =
      ObservationHarness.run(ObservationHarness.Config.copy(requiredEvents = withOpen)) { h =>
        for {
          _        <- eventsThenClose(h)
          _        <- h.waitFor(RetryWindow * 2)
          writes   <- h.writes
          warnings <- h.warnings
        } yield (writes, warnings)
      }
    assertEquals(List(label.getName), writes.map(_.file).toList)
    assertEquals(
      ("EPICS EXT_END_OBS" :: collected).filterNot(_ == "EPICS EXT_START_OBS").sorted,
      writes.head.keywords
    )
    assertEquals(1, warnings.count(w => w.contains("missing") && w.contains("EXT_START_OBS")))
  }
}
