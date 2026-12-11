package edu.gemini.aspen.gds.observations

import cats.effect.{ Async, Clock, Ref }
import cats.effect.std.QueueSink
import cats.effect.syntax.all._
import cats.syntax.all._
import edu.gemini.aspen.gds.configuration.ObservationConfig
import edu.gemini.aspen.gds.keywords.{ CollectedKeyword, KeywordManager }
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.gds.syntax.all._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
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
    (Ref.of(Map[DataLabel, LabelItem[F]]()),
     Ref.of(Map[DataLabel, FiniteDuration]())
    ).mapN { (labels, finished) =>
      // The keywords of the whole label live under the file named after it. For an
      // instrument with one file per label that is the file itself.
      def labelFile(dataLabel: DataLabel): FileId = FileId(dataLabel, dataLabel.getName)

      val newExpiration: F[FiniteDuration] = Clock[F].realTime.map(_ + config.lifespan)

      def markFinished(dataLabel: DataLabel): F[Unit] =
        newExpiration.flatMap(expiration => finished.update(_.updated(dataLabel, expiration)))

      def modifyLabel(dataLabel: DataLabel)(f: LabelItem[F] => LabelItem[F]): F[Unit] =
        labels.update(_.updatedWith(dataLabel)(_.map(f)))

      def addLabel(dataLabel: DataLabel, opened: Boolean): F[LabelItem[F]] =
        for {
          expiration <- newExpiration
          item        = LabelItem[F](Map.empty, Set.empty, expiration, opened, closed = false)
          _          <- labels.update(_.updated(dataLabel, item))
          _          <- keywordManager.initialize(labelFile(dataLabel))
        } yield item

      def addFile(item: LabelItem[F], file: FileId): F[ObservationFSM[F]] = {
        val initial: Set[ObservationEvent] =
          if (item.opened) Set(ObservationEvent.EXT_START_OBS) else Set.empty
        for {
          fsm <- ObservationFSM(config.eventRetries, config.requiredEvents, file, obsStateQ, initial)
          _   <- keywordManager.initialize(file).unlessA(file == labelFile(file.dataLabel))
          _   <- modifyLabel(file.dataLabel)(i => i.copy(files = i.files.updated(file.name, fsm)))
          _   <- fsm.stopObservation.whenA(item.closed)
        } yield fsm
      }

      def removeKeywords(dataLabel: DataLabel, item: LabelItem[F]): F[Unit] =
        (item.files.keySet + dataLabel.getName).toList
          .traverse_(name => keywordManager.delete(FileId(dataLabel, name)))

      def logEvent(stateEvent: ObservationStateEvent): F[Unit] =
        logger.infoF(s"Got an event $stateEvent")

      def ignoreLate(event: ObservationStateEvent): F[Unit] =
        logger.warningF(s"Ignoring late event for finished observation: $event")

      new ObservationManager[F] {
        def process(stateEvent: ObservationStateEvent): F[Unit] =
          stateEvent match {
            case Start(dataLabel) =>
              for {
                _ <- logger.infoF(s"Starting observation $dataLabel")
                _ <- finished.update(_ - dataLabel)
                i <- labels.get.map(_.get(dataLabel))
                _ <- i match {
                       case Some(item) if !item.opened =>
                         modifyLabel(dataLabel)(_.copy(opened = true))
                       case _                          =>
                         i.traverse_(old =>
                           logger.severeF(
                             s"A new start event has been received for observation $dataLabel, which already exists. Overwriting old observation."
                           ) >> removeKeywords(dataLabel, old)
                         ) >> addLabel(dataLabel, opened = true).void
                     }
                _ <- obsStateQ.offer(
                       CollectKeywords(labelFile(dataLabel), ObservationEvent.EXT_START_OBS)
                     )
                _ <- i.filterNot(_.opened).traverse_(_.files.values.toList.traverse_(_.startObservation))
              } yield ()

            case e @ Stop(dataLabel) =>
              withLabel(dataLabel, e, create = true) { item =>
                for {
                  _     <- addFile(item, labelFile(dataLabel))
                             .whenA(item.files.isEmpty && item.done.isEmpty)
                  _     <- modifyLabel(dataLabel)(_.copy(closed = true))
                  files <- labels.get.map(_.get(dataLabel).foldMap(_.files.values.toList))
                  _     <- files.traverse_(_.stopObservation)
                  _     <- deleteIfOver(dataLabel)
                } yield ()
              }

            case Abort(dataLabel) =>
              logger.warningF(s"Received Abort event for observation $dataLabel") >>
                obsStateQ.offer(Delete(dataLabel))

            case Delete(dataLabel) =>
              logger.infoF(s"Removing observation $dataLabel") >>
                labels.get.flatMap(_.get(dataLabel).traverse_(removeKeywords(dataLabel, _))) >>
                labels.update(_ - dataLabel) >> markFinished(dataLabel)

            case e @ AddObservationEvent(file, obsEvent) =>
              logEvent(e) *> withLabel(file.dataLabel, e, create = true) { item =>
                if (item.done(file.name)) ignoreLate(e)
                else
                  for {
                    fsm        <- item.files.get(file.name).fold(addFile(item, file))(_.pure[F])
                    expiration <- newExpiration
                    _          <- modifyLabel(file.dataLabel)(_.copy(expiration = expiration))
                    _          <- fsm.addObservationEvent(obsEvent)
                  } yield ()
              }

            case e @ AddKeyword(dataLabel, keyword) =>
              withLabel(dataLabel, e, create = true) { item =>
                logger
                  .warningF(
                    s"Keyword $keyword for $dataLabel arrived after these files were written: ${item.done.mkString(",")}"
                  )
                  .whenA(item.done.nonEmpty) >>
                  keywordManager.add(labelFile(dataLabel), keyword)
              }

            case e @ AddFileKeyword(file, keyword) =>
              withLabel(file.dataLabel, e, create = true) { item =>
                if (item.done(file.name))
                  logger.warningF(s"Received, too late, keyword $keyword for observation $file")
                else
                  addFile(item, file).unlessA(item.files.contains(file.name)) >>
                    keywordManager.add(file, keyword)
              }

            case e @ CollectKeywords(file, obsEvent) =>
              logEvent(e) *> withLabel(file.dataLabel, e, create = false)(item =>
                keywordManager.collect(file, obsEvent).unlessA(item.done(file.name))
              )

            case Step(file) =>
              labels.get.flatMap(_.get(file.dataLabel).flatMap(_.files.get(file.name)).traverse_(_.step))

            case e @ Complete(file) =>
              // Waiting for keywords can take seconds, so it runs off the queue to keep
              // other observations moving.
              withLabel(file.dataLabel, e, create = false) { item =>
                val label = labelFile(file.dataLabel)
                (for {
                  own    <- keywordManager.get(file)
                  shared <- if (file == label) List.empty[CollectedKeyword].pure[F]
                            else keywordManager.get(label)
                  kws     = own ++ shared
                  _      <-
                    logger.infoF(s"Got these keywords for $file:\n\t${kws.mkString("\n\t")}")
                  _      <- fitsQ.offer((file, kws))
                } yield ())
                  .handleErrorWith(e =>
                    logger.severeF(s"Failed to complete observation $file: ${e.getMessage}", e)
                  )
                  .guarantee(obsStateQ.offer(FileDone(file)))
                  .start
                  .void
                  .unlessA(item.done(file.name))
              }

            case FileDone(file) =>
              modifyLabel(file.dataLabel)(i =>
                i.copy(files = i.files - file.name, done = i.done + file.name)
              ) >>
                keywordManager.delete(file).unlessA(file == labelFile(file.dataLabel)) >>
                deleteIfOver(file.dataLabel)

            case PurgeStale =>
              for {
                _    <- logger.infoF("Checking for expired observations.")
                keys <- labels.get.map(_.keys.toList)
                now  <- Clock[F].realTime
                _    <- keys.traverse(purgeIfNeeded(_, now))
                _    <- finished.update(_.filter { case (_, expiration) => expiration >= now })
              } yield ()
          }

        def withLabel(dataLabel: DataLabel, event: ObservationStateEvent, create: Boolean)(
          action: LabelItem[F] => F[Unit]
        ): F[Unit] =
          (labels.get.map(_.get(dataLabel)), finished.get.map(_.contains(dataLabel))).tupled.flatMap {
            case (None, true) => ignoreLate(event)

            case (None, false) =>
              (logger.warningF(s"Observation not found for event: $event") >>
                addLabel(dataLabel, opened = false).flatMap(action)).whenA(create)

            case (Some(item), _) =>
              logger.infoF(s"with obs item $event") *> action(item)
          }

        // A closed label with no file left open has nothing more to write.
        def deleteIfOver(dataLabel: DataLabel): F[Unit] =
          labels.get.flatMap(
            _.get(dataLabel).traverse_(item =>
              process(Delete(dataLabel)).whenA(item.closed && item.files.isEmpty)
            )
          )

        def purgeIfNeeded(dataLabel: DataLabel, now: FiniteDuration): F[Unit] =
          labels.get.flatMap(_.get(dataLabel) match {
            case Some(item) if item.expiration < now =>
              logger.infoF(s"Purging observation $dataLabel due to expiration") >>
                obsStateQ.offer(Delete(dataLabel))
            case _                                   => F.unit
          })

      }
    }

  /** The files of one dataset label: those still collecting, by name, and those already handled. */
  final case class LabelItem[F[_]](
    files:      Map[String, ObservationFSM[F]],
    done:       Set[String],
    expiration: FiniteDuration,
    opened:     Boolean,
    closed:     Boolean
  )
}
