package edu.gemini.aspen.gds.keywords

import cats.effect.kernel._
import cats.effect.std.MapRef
import cats.effect.syntax.all._
import cats.syntax.all._
import edu.gemini.aspen.gds.configuration.RetryConfig
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.syntax.all._
import edu.gemini.aspen.giapi.data.ObservationEvent
import java.util.logging.Logger

sealed trait KeywordManager[F[_]] {
  def initialize(file: FileId): F[Unit]
  def get(file:        FileId): F[List[CollectedKeyword]]
  def add(file:        FileId, keyword: CollectedKeyword): F[Unit]
  def collect(file:    FileId, event:   ObservationEvent): F[Unit]
  def delete(file:     FileId): F[Unit]
}

object KeywordManager {
  private val logger = Logger.getLogger(this.getClass.getName)

  def apply[F[_]](
    retryConfig: RetryConfig,
    collectors:  KeywordCollector[F]*
  )(implicit F: Async[F]): F[KeywordManager[F]] =
    MapRef.ofConcurrentHashMap[F, FileId, KeywordItem]().map { mapref =>
      new KeywordManager[F] {

        def initialize(file: FileId): F[Unit] =
          logger.infoF(s"Initializing keyword manager for observation $file") >>
            logIfExists(file) >>
            mapref.setKeyValue(file, KeywordItem(0, List.empty))

        def get(file: FileId): F[List[CollectedKeyword]] =
          tryGet(file, retryConfig.retries)

        def add(file: FileId, keyword: CollectedKeyword): F[Unit] =
          mapref
            .modifyKeyValueIfSet(file,
                                 item => item.copy(keywords = keyword :: item.keywords) -> true
            )
            .flatMap {
              case None    =>
                logger
                  .warningF(s"Received, too late, keyword $keyword for observation $file")
              case Some(_) => logger.infoF(s"Added keyword $keyword to observation $file")
            }

        def collect(file: FileId, event: ObservationEvent): F[Unit] = {
          val count = makeCounter(file)
          val adder = adderFunc(file)
          logger.infoF(s"Collecting keywords for observation $file, event $event") >>
            collectors.parTraverseN(10)(_.collect(event, count, adder)).void
        }

        def delete(file: FileId): F[Unit] = logger.infoF(
          s"Removing keywords for observation $file"
        ) >> mapref.unsetKey(file)

        private def updateCount(file: FileId, incr: Int): F[Unit] =
          mapref.updateKeyValueIfSet(file,
                                     item => item.copy(waitingCount = item.waitingCount + incr)
          )

        private def makeCounter(file: FileId): Count[F] = new Count[F] {
          def incr: F[Unit] = updateCount(file, 1)
          def decr: F[Unit] = updateCount(file, -1)
        }

        private def adderFunc(file: FileId): CollectedKeyword => F[Unit] =
          ckw => add(file, ckw)

        private def tryGet(file: FileId, remaining: Int): F[List[CollectedKeyword]] =
          mapref(file).get.flatMap {
            case None                                             =>
              logger.severeF(
                s"Observation $file not found - no collected keywords are available"
              ) >> List.empty.pure[F]
            case Some(ki) if ki.waitingCount > 0 && remaining > 0 =>
              logger.infoF(
                s"Waiting for ${ki.waitingCount} keywords for observation $file, $remaining attempts left"
              ) >> Async[F].sleep(retryConfig.sleep) >> tryGet(file, remaining - 1)
            case Some(ki) if ki.waitingCount > 0                  =>
              logger.warningF(
                s"Waiting for ${ki.waitingCount} keywords for observation $file, no attempts left. Returning what we have"
              ) >> ki.keywords.pure[F]
            case Some(ki)                                         =>
              logger.infoF(s"Returning keywords for observation $file") >> ki.keywords
                .pure[F]
          }

        def logIfExists(file: FileId): F[Unit] =
          mapref(file).get.flatMap {
            case None       => F.unit
            case Some(item) =>
              if (item.keywords.isEmpty) F.unit
              else
                logger.severeF(
                  s"A new keyword manager is being initialized for observation $file, which already exists. Overwriting old keywords."
                )
          }
      }
    }

  final case class KeywordItem(waitingCount: Int, keywords: List[CollectedKeyword])
}
