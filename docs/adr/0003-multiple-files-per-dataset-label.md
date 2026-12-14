# Track files, not dataset labels, in GDS

Status: proposed (2026-12-04, revised 2026-12-11)

Scorpio produces several FITS files for one observe command. Observe still
sends one dataset label, such as `S20250603S0001`. The instrument writes
files named after the label plus a suffix, such as `S20250603S0001_5`. The
number of files is not known in advance: a nod-and-shift sequence adds files
on every nod, and some files stay open across all nods.

GDS today assumes one dataset label is one file. The event tracker
(`ObservationFSM`), the keyword store (`KeywordManager`), and the FITS writer
(`FitsFileProcessor`) are all keyed by `DataLabel`. That assumption breaks
for Scorpio in two ways. Events for different files overwrite each other, and
`ObservationFSM` drops a repeated event for the same label as a duplicate, so
the second nod would lose its `OBS_END_ACQ`.

GDS will track each file on its own, grouped under the dataset label. An
existing instrument is the case of one file whose name is the label.

## Decisions

- **The tracked unit is a file.** A file is identified by its dataset label
  and its file name:

  ```scala
  final case class FileId(dataLabel: DataLabel, name: String)
  ```

  Each file has its own `ObservationFSM` and its own collected keywords. The
  dataset label holds what belongs to the whole observe command: the keywords
  that Observe sends for the label, the closed flag, and the expiration time.

- **Every observation event names the file and the label.** The JMS message
  already has `OBSEVENT_FILENAME`, which holds the label today. It gains one
  optional string property, `OBSEVENT_DATALABEL`. Scorpio sets
  `OBSEVENT_FILENAME` to the file name and `OBSEVENT_DATALABEL` to the label.
  When the property is absent, the label is the file name. File events
  already carry both `FILENAME` and `DATALABEL`.

- **GDS creates a file entry on the first message that names the file.** The
  message is an observation event from the instrument, or a `keywords` or
  `close-observation` request from Observe. JMS and HTTP do not guarantee
  order, so either can come first. The instrument does not register a file
  list.

- **The observation events stay on a JMS topic.** Observe listens to the
  same events to learn the file names, next to GDS.

- **An event can arrive before `open-observation`.** JMS and HTTP do not
  guarantee order. GDS creates the label and the file entry, and stores the
  keywords that it collects for the file. When `open-observation` arrives,
  GDS adds the keywords from Observe to the label and keeps the data that it
  already has. A second `open-observation` for the same label still
  starts the label over.

- **Scorpio waits for `open-observation` through its required events.**
  `open-observation` records `EXT_START_OBS`. The Scorpio list of required
  events includes it, and the default list does not. A missing open is a
  missing event: GDS waits for the retry window, then writes the file with
  what it has and logs the missing event. No rule names an instrument.

- **GDS does not parse file names.** The link between a file and its label
  comes from the message, not from a naming convention such as
  `<label>_<suffix>`.

- **Keywords are collected for each file at the events of that file.** A
  file from nod A and a file from nod B get telescope values that were read
  at their own events. The collectors do not change.

- **The required events are configuration.** `ObservationFSM` had a
  hard-coded list of the events that a file needs before GDS writes it. The
  list is now a setting for each instrument. The default is the old list,
  which includes `EXT_END_OBS`. Scorpio uses the default plus
  `EXT_START_OBS`.

- **Observe can send keywords for one file.** The `keywords` request takes
  an optional `file_name`. With it, GDS stores the keywords on that file.
  Without it, GDS stores them on the label and merges them into every file
  of the label when it writes the file. Observe sends its "before" keywords
  on the first event that it sees for a file, and its "after" keywords on
  the `OBS_END_ACQ` of that file.

- **Observe can close one file.** The `close-observation` request takes an
  optional `file_name`. With it, GDS records `EXT_END_OBS` for that file
  only. Without it, GDS closes the label: it records `EXT_END_OBS` for every
  file of the label that is still open.

- **GDS writes a file as soon as its required events are complete.** For a
  file that Observe closes, that is when both its close and its
  `OBS_END_DSET_WRITE` are present, in any order. Files from the first nod
  reach the destination directory while the sequence continues.

- **A close for one file does not start the wait for missing events.**
  Observe closes a file at its `OBS_END_ACQ`, before the instrument finishes
  writing it. GDS must not write the file after a timeout while the
  instrument still writes.

- **A missing close does not hold a file back for long.** `OBS_END_DSET_WRITE`
  starts the wait for missing events, as it does today. A file that has it
  and gets no close is written after the retry window, without
  `EXT_END_OBS`. The label close gives `EXT_END_OBS` to the files that are
  still open at that time and starts the same wait for them. GDS drops the label when it
  is closed and no file is left open. An event for a new file that arrives
  after that is ignored.

- **Other instruments do not change.** With no `OBSEVENT_DATALABEL` and no
  `file_name`, an instrument has one file per label, and GDS writes that
  file after `close-observation`, as it does today. IGRINS-2 uses the same
  JSON requests and sends no `file_name`. GHOST uses XML-RPC, which does not
  change. The existing GDS tests must pass with no edits.

- **`open-observation` and `abort-observation` do not change.** Both act on
  the label.

## Flow for Scorpio

```mermaid
sequenceDiagram
    participant O as Observe
    participant G as GDS
    participant S as Scorpio

    O->>G: open-observation(label, keywords)
    Note over G: store keywords on the label
    O->>S: observe(label)

    loop each file
        S->>G: OBS_PREP(file, label)
        Note over G: create the file entry, collect keywords
        S->>O: OBS_PREP(file, label)
        O->>G: keywords(label, file, "before" keywords)
        S->>G: OBS_START_ACQ(file, label)
        S->>G: OBS_END_ACQ(file, label)
        S->>O: OBS_END_ACQ(file, label)
        O->>G: keywords(label, file, "after" keywords)
        O->>G: close-observation(label, file)
        S->>G: OBS_START_DSET_WRITE(file, label)
        S->>G: OBS_END_DSET_WRITE(file, label)
        Note over G: merge label keywords, write the file
    end

    S-->>O: observe completed
    O->>G: close-observation(label)
    Note over G: close the files still open, drop the label when all are written
```

Each event in the loop is sent once for each file, to GDS and to Observe.
Files with a longer life, such as the visible-channel files that stay open
across all nods, send their last events only at the end of the sequence.

## Consequences

- **Keywords that arrive late do not reach files that GDS already wrote.**
  GDS logs a label keyword and adds it to the files that are still open. It
  logs and drops a keyword for a file that it already wrote.
- **A keyword row tied to `EXT_END_OBS` is collected for each file at its
  close.** The validator needs no rule for such rows.
- **A file without `OBS_END_DSET_WRITE` waits for the label close.** A close
  for that file alone does not make GDS write it.
- **A close that is later than the retry window misses its file.** GDS
  wrote the file without `EXT_END_OBS` and without the keywords that came
  with the close. The retry window of Scorpio must be longer than the delay
  Observe can have.
- **GDS must remember finished files, not finished labels.** Today it
  ignores late events for a label that finished. With several files, the
  first file to finish would hide the events of the others.
- **A keyword row tied to `EXT_START_OBS` is collected once, on the label.**
  No file exists when Observe opens the observation, so every file gets the
  same value.
- **The expiration time must move forward on each event.** GDS sets it once
  today, when it creates the entry. A file that stays open across all nods
  would be purged in the middle of a long sequence.
- **Observe sends the file name keyword.** The Scorpio keyword file has
  `ORIGNAME` as a keyword from Observe. Observe learns the file names from
  the events and sends it for each file.
- **Abort does not remove files that GDS already wrote.** Abort drops the
  files that are still open. This is accepted.
- **GDS does not see a file that sends no event.** Such a file is not copied
  to the destination directory.
- **Several files can finish at the same moment.** The FITS queue writes one
  file at a time. Each file has its own source and destination path, so GDS
  can write a few files in parallel if the serial queue proves too slow. No
  transfer time has been measured yet.
- **Scorpio must use one spelling for a file name in every event.** The
  sequence diagram from the instrument team mixes `S20250603S001_5` and
  `S20250603S0001_5.fits`.

## Alternatives rejected

- **The instrument registers a file list with `openObservation(imageIdList)`
  and closes each file.** This is the flow in the sequence diagram from the
  instrument team. It adds two calls whose order against the JMS events
  matters, and it needs the file list before the events. Events that name
  both the file and the label carry the same information.
- **GDS derives the label from the file name.** A naming convention fails
  without an error when a label or a suffix has an unexpected character.
- **GDS always holds every file until the label close.** Each file would
  get every keyword, but no file would reach the destination directory
  before the end of the sequence. This is now only the fallback for a file
  that Observe does not close.
- **GDS never writes a file whose label was not opened.** The file would
  stay in the source directory until someone moved it by hand. Every other
  missing event ends in a write after the wait, and the open now does too.
- **Observe sends all its keywords in `open-observation`.** Observe does not
  know the values for the end of an exposure, such as airmass, when it opens
  the observation.
- **A separate close signal next to the events.** It would need a new
  setting and its own timeout. `EXT_END_OBS` for one file gives the same
  result with the existing state machine.
