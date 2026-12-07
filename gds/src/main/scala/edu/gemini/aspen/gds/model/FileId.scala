package edu.gemini.aspen.gds.model

import edu.gemini.aspen.giapi.data.DataLabel

/** A FITS file that GDS tracks, grouped under the dataset label of its observe command. */
final case class FileId(dataLabel: DataLabel, name: String) {
  override def toString: String =
    if (name == dataLabel.getName) name else s"$name ($dataLabel)"
}
