package edu.gemini.aspen.gds.seqexec

import cats.effect.IO
import cats.effect.std.Queue
import cats.effect.unsafe.implicits.global
import edu.gemini.aspen.gds.model.FileId
import edu.gemini.aspen.gds.observations.ObservationStateEvent
import edu.gemini.aspen.gds.observations.ObservationStateEvent._
import edu.gemini.aspen.giapi.data.{ DataLabel, ObservationEvent }
import org.http4s._
import org.http4s.implicits._
import org.junit.Assert._
import org.junit.Test

class SeqexecServerTest {
  private val label   = new DataLabel("S20250603S0001")
  private val file    = FileId(label, "S20250603S0001_1")
  private val keyword = """{"keyword":"AMEND","value_type":"DOUBLE","value":"1.2"}"""

  /** Posts the body and returns the reply status and what reached the observation queue. */
  private def post(path: String, body: String): (Status, List[String]) =
    (for {
      q      <- Queue.unbounded[IO, ObservationStateEvent]
      reply  <- SeqexecServer
                  .routes(q)
                  .orNotFound
                  .run(Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(body))
      events <- q.tryTakeN(None)
    } yield (reply.status, events.map(describe))).unsafeRunSync()

  private def describe(e: ObservationStateEvent): String = e match {
    case AddKeyword(l, kw)     => s"AddKeyword($l, ${kw.keyword.key})"
    case AddFileKeyword(f, kw) => s"AddFileKeyword(${f.name}, ${kw.keyword.key})"
    case other                 => other.toString
  }

  @Test
  def keywordsWithoutFileNameAreForTheLabel(): Unit =
    assertEquals(
      (Status.Ok, List(s"AddKeyword($label, AMEND)")),
      post("/keywords", s"""{"data_label":"$label","keywords":[$keyword]}""")
    )

  @Test
  def keywordsWithFileNameAreForThatFile(): Unit =
    assertEquals(
      (Status.Ok, List(s"AddFileKeyword(${file.name}, AMEND)")),
      post("/keywords",
           s"""{"data_label":"$label","file_name":"${file.name}","keywords":[$keyword]}"""
      )
    )

  @Test
  def closeWithoutFileNameClosesTheLabel(): Unit =
    assertEquals(
      (Status.Ok, List(Stop(label).toString)),
      post("/close-observation", s"""{"data_label":"$label"}""")
    )

  @Test
  def blankFileNameMeansTheLabel(): Unit =
    assertEquals(
      (Status.Ok, List(Stop(label).toString)),
      post("/close-observation", s"""{"data_label":"$label","file_name":" "}""")
    )

  @Test
  def closeWithFileNameClosesThatFile(): Unit =
    assertEquals(
      (Status.Ok, List(AddObservationEvent(file, ObservationEvent.EXT_END_OBS).toString)),
      post("/close-observation", s"""{"data_label":"$label","file_name":"${file.name}"}""")
    )
}
