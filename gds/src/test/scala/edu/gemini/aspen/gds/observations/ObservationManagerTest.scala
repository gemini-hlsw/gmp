package edu.gemini.aspen.gds.observations

import cats.effect.{ IO, Resource }
import cats.effect.std.Queue
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import edu.gemini.aspen.gds.configuration.{ ObservationConfig, RetryConfig }
import edu.gemini.aspen.gds.keywords.{ CollectedKeyword, Count, KeywordCollector, KeywordManager }
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import fs2.Stream
import org.junit.Assert._
import org.junit.Test
import scala.concurrent.duration._

class ObservationManagerTest {
  private val observationConfig =
    ObservationConfig(1.hour, 12.hours, RetryConfig(0, 10.millis), ObservationConfig.DefaultRequiredEvents)

  private type FitsRequest = (FileId, List[CollectedKeyword])

  private def file(label: DataLabel): FileId = FileId(label, label.getName)

  // A collector whose keywords never arrive, so completing the observation waits for them.
  private val neverArrives: KeywordCollector[IO] = new KeywordCollector[IO] {
    def collect(
      event: ObservationEvent,
      count: Count[IO],
      adder: CollectedKeyword => IO[Unit]
    ): IO[Unit] = count.incr
  }

  private def running(
    keywordRetries: RetryConfig,
    collectors:     KeywordCollector[IO]*
  ): Resource[IO, (Queue[IO, ObservationStateEvent], Queue[IO, FitsRequest])] =
    for {
      obsStateQ <- Resource.eval(Queue.unbounded[IO, ObservationStateEvent])
      fitsQ     <- Resource.eval(Queue.unbounded[IO, FitsRequest])
      kwMgr     <- Resource.eval(KeywordManager[IO](keywordRetries, collectors: _*))
      obsMgr    <- Resource.eval(ObservationManager(observationConfig, kwMgr, obsStateQ, fitsQ))
      _         <- Stream.fromQueueUnterminated(obsStateQ).foreach(obsMgr.process).compile.drain.background
    } yield (obsStateQ, fitsQ)

  private val fastKeywords = RetryConfig(0, 10.millis)

  @Test
  def lateEventAfterDeleteDoesNotWriteAFile(): Unit = {
    val label = new DataLabel("S20261203S0001.fits")
    val written = running(fastKeywords).use { case (obsStateQ, fitsQ) =>
      obsStateQ.offer(Start(label)) >>
        obsStateQ.offer(Delete(label)) >>
        obsStateQ.offer(AddObservationEvent(file(label), ObservationEvent.OBS_END_DSET_WRITE)) >>
        IO.sleep(500.millis) >>
        fitsQ.tryTake
    }.unsafeRunSync()
    assertEquals(None, written.map(_._1))
  }

  @Test
  def eventForUnknownObservationStillStartsIt(): Unit = {
    val label = new DataLabel("S20261203S0002.fits")
    val written = running(fastKeywords).use { case (obsStateQ, fitsQ) =>
      obsStateQ.offer(AddObservationEvent(file(label), ObservationEvent.OBS_END_DSET_WRITE)) >>
        fitsQ.take.timeout(5.seconds)
    }.unsafeRunSync()
    assertEquals(file(label), written._1)
  }

  @Test
  def slowKeywordsDoNotBlockOtherObservations(): Unit = {
    val slow = new DataLabel("S20261203S0003.fits")
    val fast = new DataLabel("S20261203S0004.fits")
    val slowKeywords = RetryConfig(20, 100.millis)
    val order = running(slowKeywords, neverArrives).use { case (obsStateQ, fitsQ) =>
      obsStateQ.offer(Start(slow)) >>
        obsStateQ.offer(CollectKeywords(file(slow), ObservationEvent.OBS_PREP)) >>
        obsStateQ.offer(Start(fast)) >>
        obsStateQ.offer(Complete(file(slow))) >>
        obsStateQ.offer(Complete(file(fast))) >>
        (fitsQ.take, fitsQ.take).tupled.timeout(10.seconds)
    }.unsafeRunSync()
    assertEquals(List(file(fast), file(slow)), List(order._1._1, order._2._1))
  }
}
