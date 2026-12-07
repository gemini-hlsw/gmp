package edu.gemini.aspen.gds.observations

import cats.effect.{ IO, Ref, Resource }
import cats.effect.std.{ Queue, QueueSink }
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import edu.gemini.aspen.gds.configuration.{ ObservationConfig, RetryConfig }
import edu.gemini.aspen.gds.fits.{ FitsKeyword, FitsValue }
import edu.gemini.aspen.gds.keywords.{ CollectedKeyword, Count, KeywordCollector, KeywordManager }
import edu.gemini.aspen.gds.model.KeywordSource
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import fs2.Stream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{ Handler, Level, LogRecord, Logger }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** One file handed to the FITS writer: when, which file, and its keywords as "SOURCE EVENT-or-KEY". */
final case class Write(at: FiniteDuration, file: String, keywords: List[String])

/**
 * Runs ObservationManager the way gds Main does, in virtual time: a single loop drains obsStateQ
 * through process, PurgeStale fires every cleanupRate, and fitsQ records each write.
 */
final class ObservationHarness private (
  obsStateQ: Queue[IO, ObservationStateEvent],
  recorded:  Ref[IO, Vector[Write]],
  logs:      ConcurrentLinkedQueue[LogRecord],
  t0:        FiniteDuration
) {

  /** Offers the event, lets the pipeline settle for one tick, and returns when it was offered. */
  def send(event: ObservationStateEvent): IO[FiniteDuration] =
    for {
      at <- elapsed
      _  <- obsStateQ.offer(event)
      _  <- IO.sleep(ObservationHarness.Tick)
    } yield at

  def sendAll(events: List[ObservationStateEvent]): IO[Unit] =
    events.foldLeft(IO.unit)((acc, e) => acc >> send(e).void)

  def waitFor(d: FiniteDuration): IO[Unit] = IO.sleep(d)

  def elapsed: IO[FiniteDuration] = IO.monotonic.map(_ - t0)

  def writes: IO[Vector[Write]] = recorded.get

  def warnings: IO[List[String]] =
    IO(logs.asScala.toList.filter(_.getLevel == Level.WARNING).map(_.getMessage))
}

object ObservationHarness {
  val Tick: FiniteDuration        = 1.second
  val EventSleep: FiniteDuration  = 5.seconds
  val EventRetries: RetryConfig   = RetryConfig(3, EventSleep)
  val RetryWindow: FiniteDuration = EventSleep * EventRetries.retries.toLong
  val Config: ObservationConfig   =
    ObservationConfig(1.hour, 12.hours, EventRetries, ObservationConfig.DefaultRequiredEvents)
  val KeywordRetries: RetryConfig = RetryConfig(3, 5.seconds)

  def run[A](config: ObservationConfig = Config)(script: ObservationHarness => IO[A]): A =
    TestControl.executeEmbed(harness(config).use(script)).unsafeRunSync()

  /** Collects one EPICS keyword for every event it is asked about, at once. */
  val collector: KeywordCollector[IO] = new KeywordCollector[IO] {
    def collect(
      event: ObservationEvent,
      count: Count[IO],
      adder: CollectedKeyword => IO[Unit]
    ): IO[Unit] =
      adder(
        CollectedKeyword.Value(FitsKeyword.unsafeFromString(s"EV${event.ordinal}"),
                               KeywordSource.Epics,
                               Some(event),
                               FitsValue.stringValue(event.name)
        )
      )
  }

  def describe(kw: CollectedKeyword): String =
    s"${kw.keywordSource.name} ${kw.event.fold(kw.keyword.key)(_.name)}"

  private def harness(config: ObservationConfig): Resource[IO, ObservationHarness] =
    for {
      logs      <- capturedLogs
      t0        <- Resource.eval(IO.monotonic)
      recorded  <- Resource.eval(Ref.of[IO, Vector[Write]](Vector.empty))
      obsStateQ <- Resource.eval(Queue.unbounded[IO, ObservationStateEvent])
      kwMgr     <- Resource.eval(KeywordManager[IO](KeywordRetries, collector))
      obsMgr    <- Resource.eval(
                     ObservationManager(config, kwMgr, obsStateQ, recordingSink(recorded, t0))
                   )
      _         <- Stream
                     .fromQueueUnterminated(obsStateQ)
                     .foreach(obsMgr.process)
                     .compile
                     .drain
                     .background
      _         <- Stream
                     .fixedDelay[IO](config.cleanupRate)
                     .foreach(_ => obsStateQ.offer(ObservationStateEvent.PurgeStale))
                     .compile
                     .drain
                     .background
    } yield new ObservationHarness(obsStateQ, recorded, logs, t0)

  private def recordingSink(
    recorded: Ref[IO, Vector[Write]],
    t0:       FiniteDuration
  ): QueueSink[IO, (DataLabel, List[CollectedKeyword])] =
    new QueueSink[IO, (DataLabel, List[CollectedKeyword])] {
      def offer(a: (DataLabel, List[CollectedKeyword])): IO[Unit] =
        IO.monotonic.flatMap { now =>
          recorded.update(_ :+ Write(now - t0, a._1.getName, a._2.map(describe).sorted))
        }

      def tryOffer(a: (DataLabel, List[CollectedKeyword])): IO[Boolean] = offer(a).as(true)
    }

  private def capturedLogs: Resource[IO, ConcurrentLinkedQueue[LogRecord]] = {
    val records = new ConcurrentLinkedQueue[LogRecord]()
    val handler = new Handler {
      def publish(r: LogRecord): Unit = { val _ = records.add(r) }
      def flush(): Unit               = ()
      def close(): Unit               = ()
    }
    Resource
      .make(IO {
        val gds = Logger.getLogger("edu.gemini.aspen.gds")
        gds.addHandler(handler)
        gds.setUseParentHandlers(false)
        gds
      }) { gds =>
        IO {
          gds.removeHandler(handler)
          gds.setUseParentHandlers(true)
        }
      }
      .map(_ => records)
  }
}
