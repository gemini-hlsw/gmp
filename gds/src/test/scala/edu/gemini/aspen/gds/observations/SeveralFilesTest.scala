package edu.gemini.aspen.gds.observations

import cats.effect.IO
import cats.syntax.all._
import edu.gemini.aspen.gds.fits.{ FitsKeyword, FitsValue }
import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.{ FileId, KeywordSource }
import edu.gemini.aspen.gds.observations.ObservationHarness.RetryWindow
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import edu.gemini.aspen.giapi.data.ObservationEvent._
import org.junit.Assert._
import org.junit.Test

/** One dataset label that owns several files, as a Scorpio observe command does. */
class SeveralFilesTest {
  private val label = new DataLabel("S20250603S0001")
  private val fileA = FileId(label, "S20250603S0001_1")
  private val fileB = FileId(label, "S20250603S0001_2")

  private def seqexec(name: String): CollectedKeyword =
    CollectedKeyword.Value(FitsKeyword.unsafeFromString(name),
                           KeywordSource.SeqExec,
                           None,
                           FitsValue.stringValue("value")
    )

  private val open: List[ObservationStateEvent] =
    List(Start(label), AddKeyword(label, seqexec("OBSERVER")))

  private val fileEvents =
    List(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_DSET_WRITE, OBS_END_DSET_WRITE)

  private def obs(file: FileId, events: List[ObservationEvent]): List[ObservationStateEvent] =
    events.map(AddObservationEvent(file, _))

  private def header(events: List[ObservationEvent], seqexec: String*): List[String] =
    (seqexec.toList.map(k => s"SEQEXEC $k") ++ events.map(e => s"EPICS ${e.name}")).sorted

  private val closedHeader = header(EXT_START_OBS :: EXT_END_OBS :: fileEvents, "OBSERVER")

  private val writeEarly =
    ObservationHarness.Config.copy(requiredEvents = fileEvents.toSet)

  @Test
  def filesOfOneLabelAreWrittenAtTheClose(): Unit = {
    val (stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, fileEvents))
        stopAt <- h.send(Stop(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (stopAt, writes)
    }

    assertEquals(
      Set(Write(stopAt, fileA.name, closedHeader), Write(stopAt, fileB.name, closedHeader)),
      writes.toSet
    )
    assertEquals(2, writes.length)
  }

  @Test
  def eachFileIsWrittenWhenItsOwnEventsComplete(): Unit = {
    val (endA, endB, writes) = ObservationHarness.run(writeEarly) { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents.init))
        endA   <- h.send(AddObservationEvent(fileA, OBS_END_DSET_WRITE))
        _      <- h.sendAll(obs(fileB, fileEvents.init))
        endB   <- h.send(AddObservationEvent(fileB, OBS_END_DSET_WRITE))
        _      <- h.send(Stop(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (endA, endB, writes)
    }

    val early = header(EXT_START_OBS :: fileEvents, "OBSERVER")
    assertEquals(
      Vector(Write(endA, fileA.name, early), Write(endB, fileB.name, early)),
      writes
    )
  }

  @Test
  def lateEventForAWrittenFileIsIgnoredWhileAnotherFileIsOpen(): Unit = {
    val (writes, warnings) = ObservationHarness.run(writeEarly) { h =>
      for {
        _        <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, List(OBS_PREP)))
        _        <- h.send(AddObservationEvent(fileA, OBS_END_DSET_WRITE))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (writes, warnings)
    }

    assertEquals(List(fileA.name), writes.map(_.file).toList)
    assertEquals(1, warnings.count(_.contains("Ignoring late event")))
  }

  @Test
  def closeWritesAFileThatMissesEventsAfterTheRetryWindow(): Unit = {
    val (stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, fileEvents.init))
        stopAt <- h.send(Stop(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (stopAt, writes)
    }

    assertEquals(
      Vector(
        Write(stopAt, fileA.name, closedHeader),
        Write(stopAt + RetryWindow,
              fileB.name,
              header(EXT_START_OBS :: EXT_END_OBS :: fileEvents.init, "OBSERVER")
        )
      ),
      writes
    )
  }

  @Test
  def abortDropsOpenFilesAndKeepsWrittenOnes(): Unit = {
    val writes = ObservationHarness.run(writeEarly) { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, fileEvents.init))
        _      <- h.send(Abort(label))
        _      <- h.send(AddObservationEvent(fileB, OBS_END_DSET_WRITE))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(List(fileA.name), writes.map(_.file).toList)
  }

  @Test
  def labelKeywordAfterAWriteReachesOnlyTheOpenFiles(): Unit = {
    val writes = ObservationHarness.run(writeEarly) { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, fileEvents.init))
        _      <- h.send(AddKeyword(label, seqexec("AIRMASS")))
        _      <- h.send(AddObservationEvent(fileB, OBS_END_DSET_WRITE))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(
      Map(
        fileA.name -> header(EXT_START_OBS :: fileEvents, "OBSERVER"),
        fileB.name -> header(EXT_START_OBS :: fileEvents, "OBSERVER", "AIRMASS")
      ),
      writes.map(w => w.file -> w.keywords).toMap
    )
  }

  @Test
  def fileThatStaysOpenIsNotPurgedWhileEventsKeepArriving(): Unit = {
    val lifespan         = ObservationHarness.Config.lifespan
    val nods             = (1 to 4).toList.map(n => FileId(label, s"S20250603S0001_n$n"))
    val (stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents.take(3)))
        _      <- nods.traverse_(nod => h.waitFor(lifespan / 2) >> h.sendAll(obs(nod, fileEvents)))
        _      <- h.sendAll(obs(fileA, fileEvents.drop(3)))
        stopAt <- h.send(Stop(label))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (stopAt, writes)
    }

    assertEquals((fileA :: nods).map(_.name).toSet, writes.map(_.file).toSet)
    assertEquals(Some(Write(stopAt, fileA.name, closedHeader)), writes.find(_.file == fileA.name))
  }

  @Test
  def eventForANewFileAfterTheCloseStillWritesWhileTheLabelIsOpen(): Unit = {
    val writes = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents.init))
        _      <- h.send(Stop(label))
        _      <- h.sendAll(obs(fileB, fileEvents))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(Set(fileA.name, fileB.name), writes.map(_.file).toSet)
    assertEquals(Some(closedHeader), writes.find(_.file == fileB.name).map(_.keywords))
  }
}
