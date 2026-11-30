package edu.gemini.aspen.gds.configuration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path, Paths }
import org.junit.Assert._
import org.junit.Test
import scala.util.Try

/**
 * Snapshot tests guarding the keyword configuration parser across Scala and
 * parser-combinators upgrades. Regenerate with -Dgds.golden.update=true.
 */
class KeywordConfigurationGoldenTest {
  private val baseDir   = Paths.get(sys.props.getOrElse("basedir", "."))
  private val goldenDir = baseDir.resolve("src/test/resources/golden")
  private val update    = sys.props.get("gds.golden.update").contains("true")

  private val edgeCases = List(
    "# leading comment",
    "   # indented comment",
    "",
    "  GPI  OBS_START_ACQ  SIMPLE  0  BOOLEAN  T  T  INSTRUMENT  none  0  \"\"  \"With CRLF\"",
    "\tGPI\tOBS_END_DSET_WRITE\tOBJECT\t0\tSTRING\tF\t\"a quoted default\"\tSTATUS\tgpi:object\t0\t\"\"\t\"\"",
    "GPI OBS_PREP KW-1_2 1 DOUBLE f 1.5 EPICS tcs:sad:ra[0] 3 \"%.3f\" \"formatted\"",
    "GPI OBS_START_ACQ MANDINT 0 INT t 0 CONSTANT none 0 \"\" \"no trailing newline\""
  ).mkString("\r\n")

  @Test
  def gpiConfiguration(): Unit =
    checkFile("gpi")

  @Test
  def igrins2Configuration(): Unit =
    checkFile("igrins2")

  @Test
  def edgeCaseText(): Unit =
    check("edge-cases", render(new KeywordConfigurationParser().parseText(edgeCases)))

  @Test
  def invalidLineReportsPosition(): Unit = {
    val text = edgeCases + "\nGPI OBS_START_ACQ lowercase 0 INT T 0 CONSTANT none 0 \"\" \"\""
    check("invalid-line", render(new KeywordConfigurationParser().parseText(text)))
  }

  @Test
  def configLinesRoundTrip(): Unit = {
    val files = List("gpi", "igrins2").map(i =>
      new String(Files.readAllBytes(instanceConf(i)), UTF_8)
    )
    (edgeCases :: files).foreach { text =>
      val items   = parseItems(text)
      val printed = items.map(_.toConfigLine).mkString("\n")
      assertTrue(items.nonEmpty)
      assertEquals(items, parseItems(printed))
    }
  }

  private def parseItems(text: String): List[KeywordConfigurationItem] = {
    val result = new KeywordConfigurationParser().parseText(text)
    assertTrue(s"Parse failed: $result", result.successful)
    result.get.collect { case Some(i: KeywordConfigurationItem) => i }
  }

  private def instanceConf(instrument: String): Path =
    baseDir.resolve(s"../instances/$instrument/src/main/config/gds-keywords.conf")

  private def checkFile(instrument: String): Unit = {
    val conf   = instanceConf(instrument)
    val parsed = render(new KeywordConfigurationParser().parseFileRawResult(conf.toString))
    val loaded = KeywordConfigurationFile
      .loadConfiguration(conf.toString)
      .fold(_.toChain.toList.map(e => s"ERROR\t$e"), items => List(s"VALID\t${items.length}"))
    check(instrument, parsed ++ ("--- validation" :: loaded))
  }

  private def render(result: KeywordConfigurationParser#ParseResult[List[Option[Any]]]): List[String] =
    if (result.successful) result.get.map {
      case None                              => "EMPTY"
      case Some(c: Comment)                  => s"COMMENT\t${c.comment}"
      case Some(i: KeywordConfigurationItem) => renderItem(i)
      case Some(other)                       => s"UNKNOWN\t$other"
    }
    else List(s"FAILURE\tline ${result.next.pos.line} column ${result.next.pos.column}")

  private def renderItem(i: KeywordConfigurationItem): String = {
    val default = Try(i.defaultValue.map(_.fitsString(i.format.value))).fold(
      e => s"THROWS ${e.getClass.getSimpleName}",
      _.fold(e => s"LEFT $e", v => s"RIGHT [$v]")
    )
    List[String](
      "ITEM",
      i.instrument.name,
      i.event.name,
      i.keyword.key,
      i.index.index.toString,
      i.dataType.repr,
      i.mandatory.mandatory.toString,
      s"[${i.nullValue.value}]",
      i.keywordSource.name,
      i.channel.name,
      i.arrayIndex.value.toString,
      s"[${i.format.getAsString}]",
      s"[${i.fitsComment.value.getOrElse("")}]",
      default
    ).mkString("\t")
  }

  private def check(name: String, lines: List[String]): Unit = {
    val actual = lines.mkString("", "\n", "\n")
    val golden = goldenDir.resolve(s"$name.golden")
    if (update) {
      Files.createDirectories(goldenDir)
      Files.write(golden, actual.getBytes(UTF_8))
      ()
    } else {
      assertTrue(s"Missing snapshot $golden, run with -Dgds.golden.update=true", Files.exists(golden))
      assertEquals(read(golden), actual)
    }
  }

  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)
}
