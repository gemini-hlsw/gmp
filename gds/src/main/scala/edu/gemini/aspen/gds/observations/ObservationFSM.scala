package edu.gemini.aspen.gds.observations

import cats.effect.{ Async, Ref }
import cats.effect.std.QueueSink
import cats.effect.syntax.all._
import cats.syntax.all._
import edu.gemini.aspen.gds.configuration.RetryConfig
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.syntax.all._
import edu.gemini.aspen.giapi.data.ObservationEvent
import java.util.logging.Logger

trait ObservationFSM[F[_]] {
  def addObservationEvent(obsEvent: ObservationEvent): F[Unit]
  def stopObservation: F[Unit]
  def startObservation: F[Unit]
  def step: F[Unit]
}

object ObservationFSM {
  private val logger = Logger.getLogger(this.getClass.getName)

  def apply[F[_]](
    retryConfig:    RetryConfig,
    requiredEvents: Set[ObservationEvent],
    file:           FileId,
    obsStateQ:      QueueSink[F, ObservationStateEvent],
    initial:        Set[ObservationEvent]
  )(implicit F: Async[F]): F[ObservationFSM[F]] =
    Ref.of[F, State](Running(initial)).map { state =>
      new ObservationFSM[F] {
        def addObservationEvent(obsEvent: ObservationEvent): F[Unit] =
          add(obsEvent, qKeywordCollection(obsEvent))

        // The keywords of the open belong to the dataset label, which collects them once.
        def startObservation: F[Unit] = add(ObservationEvent.EXT_START_OBS, F.unit)

        def add(obsEvent: ObservationEvent, collect: F[Unit]): F[Unit] = state.modify {
          case st @ Running(events) =>
            if (events.contains(obsEvent))
              st -> logger.warningF(
                s"Duplicate event $obsEvent received for running observation $file"
              )
            else if (obsEvent === ObservationEvent.OBS_END_DSET_WRITE)
              WaitingForEvents(events + obsEvent, retryConfig.retries) -> (logger.infoF(
                s"Received $obsEvent for observation $file"
              ) >> collect >> qStep)
            else
              Running(events + obsEvent)                               -> (logger.infoF(
                s"Added $obsEvent to running observation $file"
              ) >> collect)

          case st @ WaitingForEvents(events, _) =>
            if (events.contains(obsEvent))
              st                                                       -> logger.warningF(
                s"Duplicate event $obsEvent received for observation $file, which was waiting for other events to complete."
              )
            else
              WaitingForEvents(events + obsEvent, retryConfig.retries) -> (logger.infoF(
                s"Received $obsEvent for observation $file, which was waiting for events to complete."
              ) >> collect >> qStep)

          case st @ _ =>
            st -> logger.infoF(
              s"Received $obsEvent for observation $file, which no longer needs events."
            )
        }.flatten

        def stopObservation: F[Unit] =
          addObservationEvent(ObservationEvent.EXT_END_OBS) *>
            state.modify {
              case Running(events) =>
                WaitingForEvents(events, retryConfig.retries) -> (logger.infoF(
                  s"Observation $file stopped by Seqexec"
                ) >> qStep)
              case st @ _          => st -> F.unit
            }.flatten

        def step: F[Unit] = state.modify {
          case st @ WaitingForEvents(_, _) => st -> waitForEvents
          case st @ _                      => st -> F.unit
        }.flatten

        def waitForEvents: F[Unit] = state.modify {
          case WaitingForEvents(events, remaining) =>
            val required = requiredEvents.diff(events)
            if (required.isEmpty)
              Completed -> (logger.infoF(
                s"All events have arrived for observation $file"
              ) >> qComplete)
            else if (remaining > 0)
              WaitingForEvents(events, remaining - 1) -> (logger.warningF(
                s"Observation $file waiting for events: ${required.mkString(",")}. $remaining attempts left"
              ) >> sleepAndRecheck)
            else
              Completed                               ->
                (logger.warningF(
                  s"Observation $file missing these events: ${required.mkString(",")}. Finishing without them."
                ) >> qComplete)
          case st @ _                              => st -> F.unit
        }.flatten

        def qKeywordCollection(obsEvent: ObservationEvent): F[Unit] =
          obsStateQ.offer(ObservationStateEvent.CollectKeywords(file, obsEvent))

        def qStep: F[Unit]     = obsStateQ.offer(ObservationStateEvent.Step(file))
        def qComplete: F[Unit] = obsStateQ.offer(ObservationStateEvent.Complete(file))

        // If we receive another event in the meantime, this will still fire. But, it doesn't really matter.
        // Receiving an event resets the attempts, so if we're still waiting, we just might have an extra check
        // to see if we've received them all. And, if we have, the state will be Completed and the check will
        // be ignored. The extra checks will litter the logs, but this should only happen if we are missing multiple
        // events - which should be rare.
        def sleepAndRecheck: F[Unit] =
          (Async[F].sleep(retryConfig.sleep) >> waitForEvents).start.void
      }
    }

  sealed trait State
  case class Running(events: Set[ObservationEvent])                          extends State
  case class WaitingForEvents(events: Set[ObservationEvent], remaining: Int) extends State
  case object Completed                                                      extends State
}
