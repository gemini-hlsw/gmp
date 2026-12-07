package edu.gemini.aspen.gds.configuration

import edu.gemini.aspen.gds.configuration.GDSConfigurationServiceFactory.RequiredEventsKey
import edu.gemini.aspen.giapi.data.ObservationEvent._
import edu.gemini.aspen.gmp.services.PropertyHolder
import java.nio.file.{ Files, Path, Paths }
import java.util.Properties
import org.junit.Assert._
import org.junit.Test
import scala.jdk.CollectionConverters._

class GDSConfigurationServiceFactoryTest {
  private val baseDir = Paths.get(sys.props.getOrElse("basedir", "."))
  private val dataDir = Files.createTempDirectory("gds-config-test")

  private val propertyHolder: PropertyHolder = {
    case "DHS_SCIENCE_DATA_PATH" | "DHS_PERMANENT_SCIENCE_DATA_PATH" => dataDir.toString
    case "APPEND_FITS_EXTENSION"                                     => "true"
    case _                                                           => null
  }

  private def defaultCfg: Map[String, String] = {
    val file  = baseDir.resolve("../src/main/config/services/edu.gemini.aspen.gds.GdsConfiguration-default.cfg")
    val props = new Properties()
    val in    = Files.newInputStream(file)
    try props.load(in)
    finally in.close()
    props.asScala.toMap + ("keywordsConfiguration" -> keywordsFile.toString)
  }

  private def keywordsFile: Path = baseDir.resolve("../src/main/config/gds-keywords.conf")

  private def configure(props: Map[String, String]): Option[GdsConfiguration] = {
    var received: Option[GdsConfiguration] = None
    new GDSConfigurationServiceFactory(propertyHolder, received = _).processProperties(props)
    received
  }

  @Test
  def absentRequiredEventsMeansTheCurrentList(): Unit =
    assertEquals(
      Some(Set(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_DSET_WRITE, OBS_END_DSET_WRITE, EXT_END_OBS)),
      configure(defaultCfg).map(_.observation.requiredEvents)
    )

  @Test
  def requiredEventsAreReadFromACommaSeparatedList(): Unit = {
    val value = " OBS_PREP,OBS_START_ACQ , OBS_END_ACQ,OBS_START_DSET_WRITE,OBS_END_DSET_WRITE"
    assertEquals(
      Some(Set(OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_DSET_WRITE, OBS_END_DSET_WRITE)),
      configure(defaultCfg + (RequiredEventsKey -> value)).map(_.observation.requiredEvents)
    )
  }

  @Test
  def unknownRequiredEventFailsConfiguration(): Unit =
    assertEquals(None, configure(defaultCfg + (RequiredEventsKey -> "OBS_PREP,OBS_FINISHED")))

  @Test
  def emptyRequiredEventsFailsConfiguration(): Unit =
    assertEquals(None, configure(defaultCfg + (RequiredEventsKey -> "")))
}
