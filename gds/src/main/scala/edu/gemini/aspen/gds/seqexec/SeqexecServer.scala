package edu.gemini.aspen.gds.seqexec

import cats.effect._
import cats.effect.std.QueueSink
import cats.syntax.all._
import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.{ FileId, KeywordSource }
import edu.gemini.aspen.gds.observations.ObservationStateEvent
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.ObservationEvent
import org.http4s._
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.implicits._
import org.http4s.ember.server._
import org.http4s.server.Router

import Decoders._

object SeqexecServer {

  // The http4s entity decoders
  implicit val kwrEntityDecoder: EntityDecoder[IO, KeywordRequest] = jsonOf[IO, KeywordRequest]
  implicit val oorEntityDecoder: EntityDecoder[IO, OpenObservationRequest] =
    jsonOf[IO, OpenObservationRequest]
  implicit val dlrEntityDecoder: EntityDecoder[IO, DataLabelRequest] = jsonOf[IO, DataLabelRequest]
  implicit val corEntityDecoder: EntityDecoder[IO, CloseObservationRequest] =
    jsonOf[IO, CloseObservationRequest]

  def apply(
    obsStateQ: QueueSink[IO, ObservationStateEvent],
    host:      Host,
    port:      Port
  ): IO[Unit] = {
    val httpApp = Router("gds-seqexec" -> routes(obsStateQ)).orNotFound

    EmberServerBuilder
      .default[IO]
      .withHost(host)
      .withPort(port)
      .withHttpApp(httpApp)
      .build
      .use(_ => IO.never)
  }

  def routes(obsStateQ: QueueSink[IO, ObservationStateEvent]): HttpRoutes[IO] = {
    def kwv2Collected(kwv: KeywordValue) =
      CollectedKeyword.Value(kwv.keyword, KeywordSource.SeqExec, none, kwv.value)

    HttpRoutes
      .of[IO] {
        case req @ POST -> Root / "keywords"          =>
          for {
            kwr <- req.as[KeywordRequest]
            _   <- kwr.keywords.traverse { kw =>
                     obsStateQ.offer(
                       kwr.fileName.fold[ObservationStateEvent](
                         AddKeyword(kwr.dataLabel, kwv2Collected(kw))
                       )(name => AddFileKeyword(FileId(kwr.dataLabel, name), kwv2Collected(kw)))
                     )
                   }
            ok  <- Ok("Success")
          } yield ok
        case req @ POST -> Root / "open-observation"  =>
          for {
            oor <- req.as[OpenObservationRequest]
            _   <-
              obsStateQ.offer(Start(oor.dataLabel))
            _   <- oor.keywords.traverse { kw =>
                     obsStateQ.offer(AddKeyword(oor.dataLabel, kwv2Collected(kw)))
                   }
            ok  <- Ok("Success")
          } yield ok
        case req @ POST -> Root / "close-observation" =>
          for {
            cor <- req.as[CloseObservationRequest]
            _   <- obsStateQ.offer(
                     cor.fileName.fold[ObservationStateEvent](Stop(cor.dataLabel))(name =>
                       AddObservationEvent(FileId(cor.dataLabel, name), ObservationEvent.EXT_END_OBS)
                     )
                   )
            ok  <- Ok("Success")
          } yield ok
        case req @ POST -> Root / "abort-observation" =>
          for {
            cor <- req.as[DataLabelRequest]
            _   <-
              obsStateQ.offer(Abort(cor.dataLabel))
            ok  <- Ok("Success")
          } yield ok
      }
  }
}
