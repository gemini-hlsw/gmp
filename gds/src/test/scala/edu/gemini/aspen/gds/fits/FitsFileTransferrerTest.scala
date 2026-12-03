package edu.gemini.aspen.gds.fits

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import edu.gemini.aspen.gds.transfer.FitsFileTransferrer
import fs2.io.file.Path
import java.nio.file.Files
import org.junit.Assert._
import org.junit.Test
import scala.jdk.CollectionConverters._

class FitsFileTransferrerTest {

  @Test
  def failedTransferLeavesNoTemporaryFile(): Unit = {
    val destDir = Files.createTempDirectory("gds-dest")
    val missing = Path.fromNioPath(destDir.resolveSibling(s"${destDir.getFileName}-missing.fits"))
    val output  = Path.fromNioPath(destDir.resolve("S20261203S0005.fits"))

    val result = FitsFileTransferrer.transfer[IO](missing, output, Map.empty, Map.empty).attempt.unsafeRunSync()

    assertTrue(result.isLeft)
    assertEquals(List.empty[String], Files.list(destDir).iterator.asScala.map(_.getFileName.toString).toList)
  }
}
