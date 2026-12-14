package edu.gemini.aspen.gds.observations

import edu.gemini.aspen.gds.fits.{ FitsKeyword, FitsValue }
import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.{ FileId, KeywordSource }
import edu.gemini.aspen.gds.observations.ObservationHarness.RetryWindow
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import edu.gemini.aspen.giapi.data.ObservationEvent._
import org.junit.Assert._
import org.junit.Test
import scala.concurrent.duration._

/** Observe sends keywords for one file and closes one file of a dataset label. */
class FileCloseTest {
  private val label = new DataLabel("S20250603S0001")
  private val fileA = FileId(label, "S20250603S0001_1")
  private val fileB = FileId(label, "S20250603S0001_2")

  private def seqexec(name: String, value: String = "value"): CollectedKeyword =
    CollectedKeyword.Value(FitsKeyword.unsafeFromString(name),
                           KeywordSource.SeqExec,
                           None,
                           FitsValue.stringValue(value)
    )

  private val open: List[ObservationStateEvent] =
    List(Start(label), AddKeyword(label, seqexec("OBSERVER")))

  private val untilEndAcq = List(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ)
  private val fileEvents  = untilEndAcq ++ List(OBS_START_DSET_WRITE, OBS_END_DSET_WRITE)

  private def obs(file: FileId, events: List[ObservationEvent]): List[ObservationStateEvent] =
    events.map(AddObservationEvent(file, _))

  private def close(file: FileId): ObservationStateEvent = AddObservationEvent(file, EXT_END_OBS)

  private def header(events: List[ObservationEvent], seqexec: String*): List[String] =
    (seqexec.toList.map(k => s"SEQEXEC $k") ++ events.map(e => s"EPICS ${e.name}")).sorted

  private val allEvents = EXT_START_OBS :: EXT_END_OBS :: fileEvents

  @Test
  def fileClosedAtEndAcqIsWrittenAsSoonAsItsDatasetIsWritten(): Unit = {
    val (endAt, writes) = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, untilEndAcq))
        _      <- h.sendAll(List(AddFileKeyword(fileA, seqexec("AMEND")), close(fileA)))
        _      <- h.waitFor(RetryWindow * 2)
        _      <- h.send(AddObservationEvent(fileA, OBS_START_DSET_WRITE))
        endAt  <- h.send(AddObservationEvent(fileA, OBS_END_DSET_WRITE))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield (endAt, writes)
    }

    assertEquals(
      Vector(Write(endAt, fileA.name, header(allEvents, "OBSERVER", "AMEND"))),
      writes
    )
  }

  @Test
  def closeInsideTheWaitWritesWhenItArrives(): Unit = {
    val (closeAt, writes) = ObservationHarness.run() { h =>
      for {
        _       <- h.sendAll(open ++ obs(fileA, fileEvents))
        _       <- h.waitFor(2.seconds)
        closeAt <- h.send(close(fileA))
        _       <- h.waitFor(RetryWindow * 2)
        writes  <- h.writes
      } yield (closeAt, writes)
    }

    assertEquals(Vector(Write(closeAt, fileA.name, header(allEvents, "OBSERVER"))), writes)
  }

  @Test
  def fileThatIsNeverClosedIsWrittenAfterTheWait(): Unit = {
    val (endAt, writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(fileA, fileEvents.init))
        endAt    <- h.send(AddObservationEvent(fileA, OBS_END_DSET_WRITE))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (endAt, writes, warnings)
    }

    assertEquals(
      Vector(Write(endAt + RetryWindow, fileA.name, header(EXT_START_OBS :: fileEvents, "OBSERVER"))),
      writes
    )
    assertEquals(1, warnings.count(w => w.contains("missing") && w.contains("EXT_END_OBS")))
  }

  @Test
  def closedFileWithoutItsDatasetWaitsForTheLabelClose(): Unit = {
    val (beforeStop, stopAt, writes) = ObservationHarness.run() { h =>
      for {
        _          <- h.sendAll(open ++ obs(fileA, untilEndAcq) :+ close(fileA))
        _          <- h.waitFor(RetryWindow * 4)
        beforeStop <- h.writes
        stopAt     <- h.send(Stop(label))
        _          <- h.waitFor(RetryWindow * 2)
        writes     <- h.writes
      } yield (beforeStop, stopAt, writes)
    }

    assertEquals(Vector.empty, beforeStop)
    assertEquals(
      Vector(
        Write(stopAt + RetryWindow,
              fileA.name,
              header(EXT_START_OBS :: EXT_END_OBS :: untilEndAcq, "OBSERVER")
        )
      ),
      writes
    )
  }

  @Test
  def keywordsOfOneFileDoNotReachAnother(): Unit = {
    val writes = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, fileEvents))
        _      <- h.sendAll(List(AddFileKeyword(fileA, seqexec("AMEND")), close(fileA), close(fileB)))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(
      Map(
        fileA.name -> header(allEvents, "OBSERVER", "AMEND"),
        fileB.name -> header(allEvents, "OBSERVER")
      ),
      writes.map(w => w.file -> w.keywords).toMap
    )
  }

  @Test
  def keywordThatArrivesBeforeTheFirstEventOfItsFileIsKept(): Unit = {
    val writes = ObservationHarness.run() { h =>
      for {
        _      <- h.sendAll(open :+ AddFileKeyword(fileA, seqexec("AMSTART")))
        _      <- h.sendAll(obs(fileA, fileEvents) :+ close(fileA))
        _      <- h.waitFor(RetryWindow * 2)
        writes <- h.writes
      } yield writes
    }

    assertEquals(
      Vector(header(allEvents, "OBSERVER", "AMSTART")),
      writes.map(_.keywords)
    )
  }

  @Test
  def keywordAndCloseForAWrittenFileAreDropped(): Unit = {
    val (writes, warnings) = ObservationHarness.run() { h =>
      for {
        _        <- h.sendAll(open ++ obs(fileA, fileEvents) ++ obs(fileB, List(OBS_PREP)))
        _        <- h.send(close(fileA))
        _        <- h.sendAll(List(AddFileKeyword(fileA, seqexec("AMEND")), close(fileA)))
        _        <- h.waitFor(RetryWindow * 2)
        writes   <- h.writes
        warnings <- h.warnings
      } yield (writes, warnings)
    }

    assertEquals(List(fileA.name), writes.map(_.file).toList)
    assertEquals(1, warnings.count(_.contains("too late")))
    assertEquals(1, warnings.count(_.contains("Ignoring late event")))
  }

  @Test
  def keywordOfAFileWinsOverTheSameKeywordOfItsLabel(): Unit = {
    val fileC  = FileId(label, "S20250603S0001_3")
    val values = ObservationHarness.run() { h =>
      for {
        _ <- h.sendAll(open ++ List(fileA, fileB, fileC).flatMap(obs(_, fileEvents)))
        _ <- h.send(AddFileKeyword(fileA, seqexec("OBSERVER", "file A")))
        _ <- h.send(AddKeyword(label, seqexec("OBSERVER", "label again")))
        _ <- h.send(AddFileKeyword(fileB, seqexec("OBSERVER", "file B")))
        _ <- h.sendAll(List(close(fileA), close(fileB), close(fileC)))
        _ <- h.waitFor(RetryWindow * 2)
        a <- h.valueOf(fileA, "OBSERVER")
        b <- h.valueOf(fileB, "OBSERVER")
        c <- h.valueOf(fileC, "OBSERVER")
      } yield List(a, b, c)
    }

    assertEquals(List("file A", "file B", "label again").map(v => Some(FitsValue.stringValue(v))),
                 values
    )
  }
}
