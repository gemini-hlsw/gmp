# How GDS works

GDS (Gemini Data System) adds FITS header keywords to the files an instrument writes. The instrument writes a FITS file and sends observation events through giapi-glue while the exposure runs. GDS collects keyword values at each event, and when the observation ends it copies the file to its permanent location with the extra keywords in the header.

This page explains the inputs GDS listens to, the states an observation moves through, how keyword values are collected and chosen, and how the file is written. All code lives in the `gds` module under `gds/src/main/scala/edu/gemini/aspen/gds/`. GMP starts it from `gmp-main` (`GdsBootstrap.scala`).

## One image from start to finish

The diagram shows one exposure when seqexec/observe opens and closes the observation. Arrows into `obsStateQ` are events on the queue. `ObservationManager` takes them off the queue one at a time and calls the other parts.

```mermaid
sequenceDiagram
    autonumber
    participant SE as Seqexec/Observe
    participant IN as Instrument
    participant Q as obsStateQ and ObservationManager
    participant FSM as ObservationFSM
    participant KM as KeywordManager
    participant COL as Collectors
    participant FP as FitsFileProcessor
    participant FS as Disk

    SE->>Q: POST open-observation (Start, AddKeyword)
    Q->>FSM: create observation, state Running
    Q->>KM: initialize, then store seqexec/observe keywords

    loop OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_READOUT, OBS_END_READOUT, OBS_START_DSET_WRITE
        IN->>Q: observation event over JMS (AddObservationEvent)
        Q->>FSM: addObservationEvent
        FSM->>Q: CollectKeywords
        Q->>COL: collect for this event
        COL-->>KM: CollectedKeyword, in the background
    end

    IN->>FS: write DHS_SCIENCE_DATA_PATH/label
    IN->>Q: OBS_END_DSET_WRITE over JMS
    Q->>FSM: addObservationEvent
    FSM->>FSM: state WaitingForEvents
    FSM->>Q: CollectKeywords, Step
    Q->>FSM: step, EXT_END_OBS missing
    FSM->>FSM: sleep observation.event.sleep, check again

    SE->>Q: POST close-observation (Stop)
    Q->>FSM: stopObservation adds EXT_END_OBS
    FSM->>Q: Step
    Q->>FSM: step, all required events present
    FSM->>FSM: state Completed
    FSM->>Q: Complete

    Q->>KM: get keywords, wait while collectors run
    KM-->>Q: collected keywords
    Q->>FP: file and keywords on fitsQ
    Q->>Q: Delete removes the observation
    FP->>FS: read source, write temp file with new cards
    FP->>FS: move to DHS_PERMANENT_SCIENCE_DATA_PATH/label
    FP->>FS: chmod, chown, delete source
```

Without seqexec/observe, the first observation event creates the observation, and the wait after `OBS_END_DSET_WRITE` runs out before the observation completes without `EXT_END_OBS`. The sections below explain each step.

## One queue drives everything

`Main.run` builds GDS as four concurrent streams.

| Stream | What it does |
| --- | --- |
| `obsProcess` | Takes `ObservationStateEvent`s from `obsStateQ` and gives each one to `ObservationManager.process`, one at a time. |
| `fitsProcess` | Takes `(FileId, List[CollectedKeyword])` pairs from `fitsQ` and writes each FITS file with `FitsFileProcessor`. |
| `seqexecServer` | An HTTP server that turns seqexec/observe requests into `ObservationStateEvent`s on `obsStateQ`. |
| `obsPurge` | Puts a `PurgeStale` event on `obsStateQ` every `observation.cleanupRate`. |

Every input becomes an `ObservationStateEvent` on `obsStateQ`. The state machine also puts its own follow-up events (`CollectKeywords`, `Step`, `Complete`, `FileDone`, `Delete`) on the same queue. Because `obsProcess` handles one event at a time, events for one observation are applied in order and never race each other.

The `ObservationStateEvent` cases are defined in `observations/ObservationStateEvent.scala`. Some events name a dataset label and some name a file.

- A **label** (`DataLabel`) identifies one observe command. Seqexec/Observe requests name a label.
- A **file** (`FileId(dataLabel, name)`, in `model/FileId.scala`) identifies one FITS file under a label. Observation events, keyword collection, and the FITS write name a file.

A label can own several files. An instrument that writes one file per observe command has one file, and its name is the label. `ObservationManager` creates a file on the first observation event that names it. A `close-observation` for a label that has no file yet creates the file named after the label.

| Event | Who sends it | Effect |
| --- | --- | --- |
| `Start(label)` | seqexec/observe `open-observation` | Creates the label entry and collects the `EXT_START_OBS` keywords for the label. If events already created the entry, opens that one and keeps its files and keywords. A second `Start` replaces the entry. |
| `AddKeyword(label, kw)` | seqexec/observe `open-observation` and `keywords` | Stores a keyword value sent by seqexec/observe on the label. Every file of the label gets it when the file is written. |
| `AddFileKeyword(file, kw)` | seqexec/observe `keywords` with `file_name` | Stores a keyword value for that file only, creating the file if it is new. Dropped with a warning when the file was already written. |
| `AddObservationEvent(file, ev)` | the instrument over JMS, and seqexec/observe `close-observation` with `file_name` | Records an observation event in the state machine of that file, creating the file if it is new. Moves the expiration of the label forward. |
| `Stop(label)` | seqexec/observe `close-observation` | Closes the label. Each file still open records `EXT_END_OBS` and starts waiting for its missing events. |
| `Abort(label)` | seqexec/observe `abort-observation` | Queues `Delete`. No file is written. |
| `CollectKeywords(file, ev)` | the state machine | Runs the keyword collectors for that event. |
| `Step(file)` | the state machine | Checks whether all required events have arrived. |
| `Complete(file)` | the state machine | Starts a background task that gathers the keywords of the file and of its label, queues the FITS write, and queues `FileDone`. |
| `FileDone(file)` | `Complete` | Forgets the file and remembers its name as done. When the label is closed and no file is left open, removes the label as `Delete` does. |
| `Delete(label)` | `Abort`, `PurgeStale` | Removes the label, its open files and their keywords, and marks the label finished. |
| `PurgeStale` | `obsPurge` timer | Queues `Delete` for each observation older than `observation.lifespan`, and forgets finished labels of the same age. |

## The two inputs

### Observation events over JMS

The instrument publishes `ObservationEvent`s through giapi-glue on the topic `edu.gemini.aspen.giapi.data.obsevents`. GMP's `JmsObservationEventListener` receives them, and the handler that `GdsBootstrap` registers turns each one into `AddObservationEvent(FileId(label, label.getName), event)`. The JMS message carries one name, so the file name is always the label.

The events, in the order `ObservationEvent` defines them:

1. `OBS_PREP`
2. `OBS_START_ACQ`
3. `OBS_END_ACQ`
4. `OBS_START_READOUT`
5. `OBS_END_READOUT`
6. `OBS_START_DSET_WRITE`
7. `OBS_END_DSET_WRITE`

Two more events are internal to GDS. `EXT_START_OBS` is added when seqexec/observe opens an observation. `EXT_END_OBS` is added when seqexec/observe closes it. Both can also arrive over JMS.

### Seqexec/Observe requests over HTTP

`seqexec/SeqexecServer.scala` serves four `POST` routes under `/gds-seqexec` on `seqexec.server.host`:`seqexec.server.port` (8088 by default). Bodies are JSON with a `data_label` field.

| Route | Body | Queued events |
| --- | --- | --- |
| `open-observation` | `data_label`, `keywords` | `Start`, then one `AddKeyword` per keyword |
| `keywords` | `data_label`, `keywords`, optional `file_name` | one `AddKeyword` per keyword, or one `AddFileKeyword` per keyword with `file_name` |
| `close-observation` | `data_label`, optional `file_name` | `Stop`, or `AddObservationEvent(file, EXT_END_OBS)` with `file_name` |
| `abort-observation` | `data_label` | `Abort` |

Each keyword is `{"keyword": "...", "value_type": "INT|DOUBLE|STRING|BOOLEAN", "value": "..."}`. The server replies `Success` as soon as the events are queued, before GDS processes them.

`file_name` names one file of the label. A request without it, or with a blank one, is for the whole label. A `close-observation` with `file_name` records `EXT_END_OBS` for that file and nothing else: it does not close the label and it does not start the wait for missing events. The file is written as soon as its other required events are present. If the close arrives before `OBS_END_DSET_WRITE`, that is the moment the event arrives. A file that gets `OBS_END_DSET_WRITE` and no close is written after the wait, without `EXT_END_OBS`.

Seqexec/Observe is optional. When no `open-observation` arrives, the first JMS event for a label creates the observation. The log shows `Observation not found for event` followed by the event being added. This was observed on a running GMP. An `open-observation` that arrives after such an event joins the same observation, so the keywords collected so far are kept. A file that was already written is not created again, and neither is a label that already finished. Their late events are dropped with `Ignoring late event for finished observation`, until a new `Start` for that label or until `observation.lifespan` passes.

## The life of an observation

`ObservationManager` keeps a map from data label to a `LabelItem`. It holds one `ObservationFSM` for each file still open, the names of the files already done, whether the label was opened and closed, and an expiration time (`now + observation.lifespan`, renewed on every observation event). `KeywordManager` keeps a parallel map from `FileId` to the keywords collected so far. The keywords of the label itself, which are the ones seqexec/observe sends and the ones collected at `EXT_START_OBS`, are stored under the file named after the label.

Each file has its own state machine, so the rest of this section applies to every file on its own.

`ObservationFSM` (`observations/ObservationFSM.scala`) has three states.

- `Running(events)` collects observation events.
- `WaitingForEvents(events, remaining)` has seen the end of the observation and checks whether the required events have arrived. `remaining` counts the checks left.
- `Completed` needs no more events.

The required events are the events a file needs before GDS writes it. They come from the optional setting `observation.requiredEvents`, a comma-separated list of `ObservationEvent` names. When the setting is absent, the required events are every `ObservationEvent` except `EXT_START_OBS`, `OBS_START_READOUT`, and `OBS_END_READOUT`. That leaves `OBS_PREP`, `OBS_START_ACQ`, `OBS_END_ACQ`, `OBS_START_DSET_WRITE`, `OBS_END_DSET_WRITE`, and `EXT_END_OBS`. An unknown name in the list is a configuration error, so GDS does not start.

The rest of this page describes the default list. With a list that leaves out `EXT_END_OBS`, the observation completes when `OBS_END_DSET_WRITE` arrives and the other listed events are present. It does not wait for `close-observation`. A list that adds `EXT_START_OBS` makes the observation wait for `open-observation` too. Like any missing event, a missing open delays the write by the wait described below and does not prevent it.

```mermaid
stateDiagram-v2
    [*] --> Running: Start, or first event for an unknown label
    Running --> Running: any event except OBS_END_DSET_WRITE (collect keywords)
    Running --> WaitingForEvents: OBS_END_DSET_WRITE, or Stop (collect keywords, Step)
    WaitingForEvents --> WaitingForEvents: new event (collect keywords, reset remaining, Step)
    WaitingForEvents --> WaitingForEvents: Step, events missing, remaining > 0 (sleep, check again)
    WaitingForEvents --> Completed: Step, all required events present
    WaitingForEvents --> Completed: Step, events missing, remaining = 0
    Completed --> [*]: Complete, then Delete
```

### Running

Each new event is added to the set, and a `CollectKeywords(file, event)` is queued. A duplicate event logs a warning and is ignored, so its keywords are not collected twice.

### Moving to WaitingForEvents

Two things end the `Running` state.

- `OBS_END_DSET_WRITE` arrives. The instrument has finished writing the file.
- `Stop` arrives from seqexec/observe `close-observation`. The FSM adds `EXT_END_OBS` and then moves to `WaitingForEvents`.

Either way, the FSM sets `remaining` to `observation.event.retries` and queues a `Step`.

### Waiting for missing events

On each `Step`, the FSM compares the events it has with the required set.

- If none are missing, it moves to `Completed` and queues `Complete`.
- If some are missing and `remaining > 0`, it logs `waiting for events: ...`, takes one from `remaining`, sleeps `observation.event.sleep`, and checks again.
- If some are missing and `remaining = 0`, it logs `missing these events: ... Finishing without them.`, moves to `Completed`, and queues `Complete`.

A new event that arrives while waiting is added, its keywords are collected, `remaining` goes back to `observation.event.retries`, and another `Step` is queued.

The usual case is `OBS_END_DSET_WRITE` from the instrument followed shortly by `close-observation` from seqexec/observe. The first one starts the wait. The second one supplies `EXT_END_OBS` and completes it. When seqexec/observe is not used and nothing sends `EXT_END_OBS`, every observation waits the full `observation.event.retries` times `observation.event.sleep` (15 seconds with the default 3 and 5 seconds) and then completes without it. Both paths were observed on a running GMP.

### Completing

`Complete(file)` asks `KeywordManager.get(file)` for the collected keywords. If some collectors are still running, `get` sleeps `keyword.collection.sleep` and asks again, up to `keyword.collection.retries` times, then returns what it has. It adds the keywords of the label when the file is not the one named after the label. GDS then puts `(file, keywords)` on `fitsQ` and queues `FileDone(file)`. This runs in a background task, so the wait does not hold up events for other observations. `FileDone` is queued even if the task fails. A label that is never closed stays in memory, with its done files, until `PurgeStale` removes it.

### Ending without a file

`Abort` and `PurgeStale` both lead to `Delete` without a FITS write. Files of the label that were already written stay in the destination directory. `PurgeStale` removes observations whose expiration has passed. This is the cleanup for observations that never received `OBS_END_DSET_WRITE` or `close-observation`.

## How keyword values are collected

The keyword configuration file (`keywordsConfiguration`, for example `src/main/config/gds-keywords.conf`) has one row per keyword. Each row names the observation event that triggers collection, the FITS keyword, the header index, the type, whether the keyword is mandatory, a default value, the source, and a source-specific channel name.

The source decides where the value comes from.

| Source | Value comes from | Collected by |
| --- | --- | --- |
| `EPICS` | An EPICS channel read at the event | `EpicsKeywordCollector` |
| `STATUS` | The status item named by the channel, from GMP's status database | `StatusKeywordCollector` |
| `PROPERTY` | The Java system property named by the channel | `PropertyKeywordCollector` |
| `CONSTANT` | The default value column | `ConstantKeywordCollector` |
| `SEQEXEC` | A value seqexec/observe posted over HTTP | not collected, sent with `AddKeyword` |
| `INSTRUMENT` | Already in the file the instrument wrote | not collected, checked when the file is written |

`CollectKeywords(file, event)` calls every collector with the event. Each collector picks its config rows for that event and starts one background task per row. The EPICS collector starts one task per channel instead. Before a task starts, the file's `waitingCount` goes up by one. When the task finishes, it stores a `CollectedKeyword` and the count goes down by one. A task never fails outright. A read error becomes `CollectedKeyword.Error` with the message.

`CollectKeywords` returns as soon as the tasks are started, so slow EPICS reads do not block the queue during the observation. The wait happens later, in `KeywordManager.get` at completion.

Values are read at the moment the event is processed. A status item that changes after `OBS_START_ACQ` does not change a keyword configured for `OBS_START_ACQ`.

## How the header card is chosen

At write time, `FitsFileProcessor.processKeywordsToCards` goes through each config row that is not `INSTRUMENT`. It looks for a collected keyword with the same keyword name, source, and event. Seqexec/Observe keywords have no event, so they match a row for any event.

| What was collected | Mandatory row | Optional row |
| --- | --- | --- |
| A value | written | written |
| An error | omitted, logged as an error | default written, logged as a warning |
| Nothing | omitted, logged as an error | default written |

One exception: a `CONSTANT` row whose value is bad is omitted even when the row is optional.

"Nothing" is the result when the row's event never arrived, or when seqexec/observe never sent the keyword. "Omitted" means the card is missing from the file, not written with a default. A mandatory `STATUS` keyword whose status item was never set was omitted on a running GMP, with the log line `Collection error for mandatory keyword: No value in StatusDatabaseService`.

## How the file is written

`FitsFileProcessor.processFile` runs once for each entry on `fitsQ`, one file at a time.

1. The source file is `DHS_SCIENCE_DATA_PATH/<name>`, where `<name>` is the name in the `FileId`. Today that name is the label, so the steps below write `<label>`. These paths come from GMP's `SimplePropertyHolder` configuration, not from the GDS configuration.
2. The destination is `DHS_PERMANENT_SCIENCE_DATA_PATH/<label>`. When `APPEND_FITS_EXTENSION` is `true` and the label does not end in `.fits`, `.fits` is added to the destination name only. When the destination already exists, GDS adds `-1`, `-2`, and so on to the name instead of overwriting.
3. `FitsFileTransferrer.transfer` streams the source in 2880-byte records into a temporary file next to the destination. For each header unit it checks that the `INSTRUMENT` keywords configured for that header index are present, and it inserts the new cards for that header index just before `END`. Header index 0 is the primary header.
4. The temporary file is moved to the destination.
5. If configured, GDS runs `chmod` (`fits.setPermissions`) and `chown` (`fits.setOwner`), with `sudo` when `useSudo` is set. Each command is stopped after about 2.5 seconds, so a `sudo` that asks for a password fails instead of hanging.
6. If `fits.deleteOriginal` is `true`, GDS deletes the source file.

Problems in the file do not stop the copy. A missing `INSTRUMENT` keyword is logged as an error, and the file is still written with the new cards. A file with no initial header, a short record, or a header longer than 2000 cards is logged, and the rest of the file is copied unchanged. If the transfer itself fails, for example because the source file does not exist, GDS logs `Error transferring fits file` and writes no destination file. The temporary file is deleted.

## Configuration

GDS reads `edu.gemini.aspen.gds.GdsConfiguration-default.cfg` and GMP's property holder at startup. `GDSConfigurationServiceFactory` validates every value. If any value is invalid, GMP logs `GDS not started due to bad configuration` and runs without GDS.

| Key | Default in `src/main/config` | Used for |
| --- | --- | --- |
| `keywordsConfiguration` | `${conf.base}/gds-keywords.conf` | The keyword rows |
| `observation.event.retries` | `3` | Checks for missing events after the end of an observation |
| `observation.event.sleep` | `5 seconds` | Wait between those checks |
| `observation.requiredEvents` | not set | The events a file needs before GDS writes it. Not set means the default list in [The life of an observation](#the-life-of-an-observation) |
| `keyword.collection.retries` | `3` | Checks for unfinished collectors at completion |
| `keyword.collection.sleep` | `5 seconds` | Wait between those checks |
| `observation.lifespan` | `12 hours` | Age at which `PurgeStale` removes an observation |
| `observation.cleanupRate` | `1 hour` | How often `PurgeStale` runs |
| `seqexec.server.host`, `seqexec.server.port` | `0.0.0.0`, `8088` | The seqexec/observe HTTP server |
| `fits.setOwner`, `fits.setPermissions`, `fits.deleteOriginal` | `true` | Post-processing steps |
| `DHS_SCIENCE_DATA_PATH` (property holder) | `/tmp` | Source directory |
| `DHS_PERMANENT_SCIENCE_DATA_PATH` (property holder) | `/tmp/` | Destination directory, which must exist |
| `APPEND_FITS_EXTENSION` (property holder) | `true` | Add `.fits` to destination names |

## Gotchas

- **A second `Start` replaces an existing observation.** A second `open-observation` for a label in progress logs a severe message and starts over with no events and no keywords. The first `open-observation` after early events does not.
- **A keyword is only collected if its event arrives.** If an observation completes without `OBS_END_ACQ`, every row for `OBS_END_ACQ` falls back to its default, or is omitted if mandatory.
- **The source name never gets `.fits`.** With `APPEND_FITS_EXTENSION=true` and the label `S20261203S0001`, GDS reads `S20261203S0001` and writes `S20261203S0001.fits`.
- **Rerunning a label does not overwrite.** A second file for the same label is written as `<label>-1.fits`.

To see these behaviors on a running GMP, use the `verify-gmp` skill (`.claude/skills/verify-gmp/features/gds-fits.md`).
