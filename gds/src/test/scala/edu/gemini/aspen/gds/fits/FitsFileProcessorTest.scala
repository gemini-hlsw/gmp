package edu.gemini.aspen.gds.fits

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import edu.gemini.aspen.gds.configuration.{
  FitsConfig,
  KeywordConfigurationItem,
  KeywordConfigurationParser
}
import edu.gemini.aspen.gds.keywords.CollectedKeyword
import edu.gemini.aspen.gds.model.{ FileId, KeywordSource }
import edu.gemini.aspen.giapi.data.DataLabel
import fs2.io.file.Path
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.Files
import org.junit.Assert._
import org.junit.Test

class FitsFileProcessorTest {
  private val row =
    """GPI OBS_PREP OBSERVER 0 STRING F NONE SEQEXEC NONE 0 "" "Observer""""

  private val config: List[KeywordConfigurationItem] =
    new KeywordConfigurationParser().parseText(row).get.collect {
      case Some(x: KeywordConfigurationItem) => x
    }

  private def card(text: String): String = text.padTo(80, ' ')

  private val emptyFits: Array[Byte] =
    List("SIMPLE  =                    T", "BITPIX  =                    8", "NAXIS   =                    0", "END")
      .map(card)
      .mkString
      .padTo(2880, ' ')
      .getBytes(US_ASCII)

  private def seqexec(value: String): CollectedKeyword =
    CollectedKeyword.Value(FitsKeyword.unsafeFromString("OBSERVER"),
                           KeywordSource.SeqExec,
                           None,
                           FitsValue.stringValue(value)
    )

  @Test
  def firstValueOfAKeywordIsTheOneWritten(): Unit = {
    val src  = Files.createTempDirectory("gds-src")
    val dest = Files.createTempDirectory("gds-dest")
    val file = FileId(new DataLabel("S20250603S0001"), "S20250603S0001_1.fits")
    Files.write(src.resolve(file.name), emptyFits)

    val fitsConfig =
      FitsConfig(Path.fromNioPath(src), Path.fromNioPath(dest), false, None, None, false)
    FitsFileProcessor[IO](fitsConfig, config)
      .processFile(file, List(seqexec("first"), seqexec("second")))
      .unsafeRunSync()

    val header = new String(Files.readAllBytes(dest.resolve(file.name)), US_ASCII)
      .grouped(80)
      .filter(_.startsWith("OBSERVER"))
      .toList
    assertEquals(1, header.size)
    assertTrue(header.head, header.head.contains("'first"))
  }
}
