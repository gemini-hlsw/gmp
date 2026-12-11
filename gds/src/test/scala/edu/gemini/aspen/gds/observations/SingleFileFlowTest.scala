package edu.gemini.aspen.gds.observations

import edu.gemini.aspen.gds.fits.{ FitsKeyword, FitsValue }
import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.{ FileId, KeywordSource }
import edu.gemini.aspen.gds.observations.ObservationHarness.{ EventSleep, RetryWindow }
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import edu.gemini.aspen.giapi.data.ObservationEvent._
import org.junit.Assert._
import org.junit.Test
import scala.concurrent.duration._

/** Pins the single-file behavior of ObservationManager: what reaches fitsQ, and when. */
class SingleFileFlowTest {
  private val label    = new DataLabel("S20250603S0001")
  private val file     = FileId(label, label.getName)
  private val observer =
    CollectedKeyword.Value(FitsKeyword.unsafeFromString("OBSERVER"),
                           KeywordSource.SeqExec,
                           None,
                           FitsValue.stringValue("Someone")
    )

  private val open: List[ObservationStateEvent] = List(Start(label), AddKeyword(label, observer))

  private def obs(events: List[ObservationEvent]): List[ObservationStateEvent] =
    events.map(AddObservationEvent(file, _))

  private val instrumentEvents = List(OBS_PREP,
                                      OBS_START_ACQ,
                                      OBS_END_ACQ,
                                      OBS_START_READOUT,
                                      OBS_END_READOUT,
                                      OBS_START_DSET_WRITE,
                                      OBS_END_DSET_WRITE
  )

  private def collected(events: ObservationEvent*): List[String] =
    events.toList.map(e => s"EPICS ${e.name}")

  /** The keywords of a file that Observe opened and closed, plus those of these instrument events. */
  private def header(events: List[ObservationEvent]): List[String] =
    ("SEQEXEC OBSERVER" :: collected((EXT_START_OBS :: EXT_END_OBS :: events)*)).sorted

  private def missingWarnings(warnings: List[String], event: ObservationEvent): List[String] =
    warnings.filter(w => w.contains("missing") && w.contains(event.name))

  @Test
  def openAllEventsAndCloseWritesOnceWhenCloseArrives(): Unit = {
    val (stopAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(instrumentEvents))
        stopAt   <- h.send(Stop(label))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (stopAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(stopAt, label.getName, header(instrumentEvents))),
      writes
    )
    assertEquals(Nil, warnings.filter(_.contains("missing")))
  }

  @Test
  def closeBeforeEndDsetWriteWritesAfterTheRetryWindow(): Unit = {
    val beforeWrite                = instrumentEvents.filterNot(_ == OBS_END_DSET_WRITE)
    val (stopAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(beforeWrite))
        stopAt   <- h.send(Stop(label))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (stopAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(stopAt + RetryWindow, label.getName, header(beforeWrite))),
      writes
    )
    assertEquals(1, missingWarnings(warnings, OBS_END_DSET_WRITE).length)
  }

  @Test
  def endDsetWriteInsideTheRetryWindowWritesWhenItArrives(): Unit = {
    val beforeWrite                = instrumentEvents.filterNot(_ == OBS_END_DSET_WRITE)
    val (lateAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(beforeWrite))
        _        <- h.send(Stop(label))
        _        <- h.waitFor(7.seconds)
        lateAt   <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (lateAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(lateAt, label.getName, header(instrumentEvents))),
      writes
    )
    assertEquals(Nil, warnings.filter(_.contains("missing")))
  }

  @Test
  def duplicateEventsAreIgnored(): Unit = {
    val withDuplicates   = List(OBS_PREP,
                              OBS_START_ACQ,
                              OBS_START_ACQ,
                              OBS_END_ACQ,
                              OBS_START_DSET_WRITE,
                              OBS_END_DSET_WRITE,
                              OBS_END_DSET_WRITE
    )
    val (stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(withDuplicates))
        stopAt <- h.send(Stop(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (stopAt, writes)
    }

    assertEquals(
      Vector(Write(stopAt, label.getName, header(withDuplicates.distinct))),
      writes
    )
  }

  @Test
  def closeWhileWaitingStartsASecondRecheckThatShortensTheRetryWindow(): Unit = {
    val withoutPrep               = instrumentEvents.filterNot(_ == OBS_PREP)
    val (endAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(withoutPrep.init))
        endAt    <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _        <- h.send(Stop(label))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (endAt, writes, warnings)
    }

    // Each recheck fiber spends a retry, so two of them end the wait after two sleeps, not three.
    assertEquals(
      Vector(Write(endAt + EventSleep * 2, label.getName, header(withoutPrep))),
      writes
    )
    assertEquals(1, missingWarnings(warnings, OBS_PREP).length)
  }

  @Test
  def eventBeforeOpenIsKeptWhenOpenArrives(): Unit = {
    val afterOpen                  = instrumentEvents.filterNot(_ == OBS_PREP)
    val (stopAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.send(AddObservationEvent(file, OBS_PREP))
        _        <- h.sendAll(open ++ obs(afterOpen))
        stopAt   <- h.send(Stop(label))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (stopAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(stopAt, label.getName, header(instrumentEvents))),
      writes
    )
    assertEquals(Nil, warnings.filter(_.contains("missing")))
  }

  @Test
  def secondOpenStartsTheObservationOver(): Unit = {
    val afterOpen                 = instrumentEvents.filterNot(_ == OBS_PREP)
    val (endAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(List(OBS_PREP)))
        _        <- h.sendAll(open ++ obs(afterOpen.init))
        endAt    <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _        <- h.send(Stop(label))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (endAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(endAt + EventSleep * 2, label.getName, header(afterOpen))),
      writes
    )
    assertEquals(1, missingWarnings(warnings, OBS_PREP).length)
  }

  @Test
  def abortBeforeEndDsetWriteNeverWrites(): Unit = {
    val writes = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(List(OBS_PREP, OBS_START_ACQ)))
        _      <- h.send(Abort(label))
        _      <- h.waitFor(ObservationHarness.Config.lifespan * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(Vector.empty, writes)
  }

  @Test
  def abortAfterEndDsetWriteDoesNotWrite(): Unit = {
    val writes = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(instrumentEvents.init))
        _      <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _      <- h.send(Abort(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(Vector.empty, writes)
  }

  @Test
  def expiredEntryIsPurgedWithoutWriting(): Unit = {
    val lifespan                          = ObservationHarness.Config.lifespan
    val cleanupRate                       = ObservationHarness.Config.cleanupRate
    val (beforePurge, writes)             = ObservationHarness.run() { h =>
      for {
        _           <- h.sendAll(open ++ obs(List(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ)))
        _           <- h.waitFor(lifespan + cleanupRate)
        beforePurge <- h.writes
        _           <- h.send(Stop(label))
        _           <- h.waitFor(RetryWindow * 2)
        writes      <- h.writes
      } yield (beforePurge, writes)
    }

    assertEquals(Vector.empty, beforePurge)
    assertEquals(Vector.empty, writes)
  }

  @Test
  def eventAfterTheWriteIsIgnored(): Unit = {
    val (stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(instrumentEvents))
        stopAt <- h.send(Stop(label))
        _      <- h.send(AddObservationEvent(file, OBS_END_DSET_WRITE))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (stopAt, writes)
    }

    assertEquals(Vector(Write(stopAt, label.getName, header(instrumentEvents))), writes)
  }
}
