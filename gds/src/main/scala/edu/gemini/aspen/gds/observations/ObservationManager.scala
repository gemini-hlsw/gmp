package edu.gemini.aspen.gds.observations

import cats.effect.{ Async, Clock, Ref }
import cats.effect.std.MapRef
import cats.effect.std.QueueSink
import cats.effect.syntax.all._
import cats.syntax.all._
import edu.gemini.aspen.gds.configuration.ObservationConfig
import edu.gemini.aspen.gds.keywords.{ CollectedKeyword, KeywordManager }
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.gds.syntax.all._
import edu.gemini.aspen.giapi.data.DataLabel
import java.util.logging.Logger
import scala.concurrent.duration._

trait ObservationManager[F[_]] {
  def process(stateEvent: ObservationStateEvent): F[Unit]
}

object ObservationManager {
  private val logger = Logger.getLogger(this.getClass.getName)

  def apply[F[_]](
    config:         ObservationConfig,
    keywordManager: KeywordManager[F],
    obsStateQ:      QueueSink[F, ObservationStateEvent],
    fitsQ:          QueueSink[F, (FileId, List[CollectedKeyword])]
  )(implicit F: Async[F]): F[ObservationManager[F]] =
    (Ref.of(Map[DataLabel, ObservationItem[F]]()),
     Ref.of(Map[DataLabel, FiniteDuration]())
    ).mapN { (refOfMap, finished) =>
      val mapref = MapRef.fromSingleImmutableMapRef(refOfMap)

      def markFinished(dataLabel: DataLabel): F[Unit] =
        Clock[F].realTime.flatMap(now =>
          finished.update(_.updated(dataLabel, now + config.lifespan))
        )

      def addDataLabel(dataLabel: DataLabel, opened: Boolean): F[ObservationItem[F]] = {
        val file = FileId(dataLabel, dataLabel.getName)
        for {
          _   <- logIfExists(dataLabel)
          now <- Clock[F].realTime
          fsm <- ObservationFSM(config.eventRetries, config.requiredEvents, file, obsStateQ)
          item = ObservationItem(file, fsm, now + config.lifespan, opened)
          _   <- mapref.setKeyValue(dataLabel, item)
          _   <- keywordManager.initialize(file)
        } yield item
      }

      def logIfExists(dataLabel: DataLabel): F[Unit] =
        mapref(dataLabel).get.flatMap {
          case None    => F.unit
          case Some(_) =>
            logger.severeF(
              s"A new start event has been received for observation $dataLabel, which already exists. Overwriting old observation."
            )
        }

      def logEvent(stateEvent: ObservationStateEvent): F[Unit] =
        logger.infoF(s"Got an event $stateEvent")

      new ObservationManager[F] {
        def process(stateEvent: ObservationStateEvent): F[Unit] =
          stateEvent match {
            case Start(dataLabel) =>
              for {
                _ <- logger.infoF(s"Starting observation $dataLabel")
                _ <- finished.update(_ - dataLabel)
                i <- mapref(dataLabel).get.flatMap {
                       case Some(item) if !item.opened =>
                         val opened = item.copy(opened = true)
                         mapref.setKeyValue(dataLabel, opened).as(opened)
                       case _                          => addDataLabel(dataLabel, opened = true)
                     }
                _ <- i.fsm.startObservation
              } yield ()

            case e @ Stop(dataLabel) => withObsItem(dataLabel, e)(_.fsm.stopObservation)

            case Abort(dataLabel) =>
              logger.warningF(s"Received Abort event for observation $dataLabel") >>
                obsStateQ.offer(Delete(dataLabel))

            case Delete(dataLabel) =>
              logger.infoF(s"Removing observation $dataLabel") >>
                mapref(dataLabel).get.flatMap(_.traverse_(i => keywordManager.delete(i.file))) >>
                mapref.unsetKey(dataLabel) >> markFinished(dataLabel)

            case e @ AddObservationEvent(file, obsEvent) =>
              logEvent(e) *> withObsItem(file.dataLabel, e)(_.fsm.addObservationEvent(obsEvent))

            case e @ AddKeyword(dataLabel, keyword) =>
              withObsItem(dataLabel, e)(i => keywordManager.add(i.file, keyword))

            case e @ CollectKeywords(file, obsEvent) =>
              logEvent(e) *> withObsItem(file.dataLabel, e)(_ =>
                keywordManager.collect(file, obsEvent)
              )

            case e @ Step(file) => withObsItem(file.dataLabel, e)(_.fsm.step)

            case e @ Complete(file) =>
              // Waiting for keywords can take seconds, so it runs off the queue to keep
              // other observations moving.
              withObsItem(file.dataLabel, e) { _ =>
                (for {
                  kws <- keywordManager.get(file)
                  _   <-
                    logger.infoF(s"Got these keywords for $file:\n\t${kws.mkString("\n\t")}")
                  _   <- fitsQ.offer((file, kws))
                } yield ())
                  .handleErrorWith(e =>
                    logger.severeF(s"Failed to complete observation $file: ${e.getMessage}", e)
                  )
                  .guarantee(obsStateQ.offer(Delete(file.dataLabel)))
                  .start
                  .void
              }

            case PurgeStale =>
              for {
                _    <- logger.infoF("Checking for expired observations.")
                keys <- refOfMap.get.map(_.keys.toList)
                now  <- Clock[F].realTime
                _    <- keys.traverse(purgeIfNeeded(_, now))
                _    <- finished.update(_.filter { case (_, expiration) => expiration >= now })
              } yield ()
          }

        def withObsItem(dataLabel: DataLabel, event: ObservationStateEvent)(
          action: ObservationItem[F] => F[Unit]
        ): F[Unit] =
          (mapref(dataLabel).get, finished.get.map(_.contains(dataLabel))).tupled.flatMap {
            case (None, true) =>
              logger.warningF(s"Ignoring late event for finished observation: $event")

            case (None, false) =>
              for {
                _    <- logger.warningF(s"Observation not found for event: $event")
                item <- addDataLabel(dataLabel, opened = false)
                _    <- action(item)
              } yield ()

            case (Some(item), _) =>
              logger.infoF(s"with obs item $event") *> action(item)
          }

        def purgeIfNeeded(dataLabel: DataLabel, now: FiniteDuration): F[Unit] =
          mapref(dataLabel).get.flatMap {
            case Some(item) if item.expiration < now =>
              logger.infoF(s"Purging observation $dataLabel due to expiration") >> obsStateQ
                .offer(
                  Delete(dataLabel)
                )
            case _                                   => Async[F].unit
          }

      }
    }

  final case class ObservationItem[F[_]](
    file:       FileId,
    fsm:        ObservationFSM[F],
    expiration: FiniteDuration,
    opened:     Boolean
  )
}
