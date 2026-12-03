# GDS FITS keywords

When the OCS sends the observation events for a data label, GDS collects the configured keywords (constants, status items, EPICS channels, properties) and writes them into the header of that label's FITS file. It moves the file from the science data path to the permanent path and deletes the original.

## Sub-features

- `gds-constant` writes a CONSTANT keyword.
- `gds-status` writes a STATUS keyword from a status item set before the observation.
- `gds-transfer` moves the file to the permanent path and deletes the original.
- `gds-seqexec` writes a SEQEXEC keyword posted to `open-observation` over HTTP.
- `gds-instrument` logs an error for a file that lacks a required INSTRUMENT keyword, then writes the file anyway.

## How to get to it (user POV)

- The detector software writes `<DHS_SCIENCE_DATA_PATH>/<label>`. Locally, `$S fits <label>`.
- The OCS sends `OBS_PREP` through `OBS_END_DSET_WRITE`, then seqexec ends the observation (`EXT_END_OBS`). Locally, `$S events <label>`.
- The result is read from `<DHS_PERMANENT_SCIENCE_DATA_PATH>/<label>`. Locally, `$S header <label>`.

## Driving it with giapi-tester

Preconditions:

- Baseline from the README.
- `logs/gmp.log` has no `GDS not started due to bad configuration`.
- Pick a fresh label ending in `.fits`, e.g. `S20261202S0001.fits`.

- **Seed status.** Run `$S drive -set verify:filter -type STRING -value H-band`, then `$S drive -get verify:filter`. Value `H-band`.
- **Detector writes file.** Run `$S fits S20261202S0001.fits`. Prints the path under `data/src/`.
- **Observation.** Run `$S events S20261202S0001.fits`. Eight `-sendObsEvent` calls, each exit 0.
- **Wait.** Run `sleep 5`. `logs/gmp.log` has `FITS file .../data/dest/S20261202S0001.fits transfer of 2880 bytes completed` and `Deleting original FITS file`.
- **Header proof.** Run `$S header S20261202S0001.fits`. The output contains `VERCONST= 'VERIFIED'` and `VERSTAT = 'H-band  '`.
- **Seqexec path.** Use a new label. Run `$S fits <label>`, then `curl -s -X POST localhost:8088/gds-seqexec/open-observation -d '{"data_label":"<label>","keywords":[{"keyword":"VERSEQ","value_type":"STRING","value":"from-seqexec"}]}'`. Send `OBS_PREP` through `OBS_END_DSET_WRITE` with `$S drive -sendObsEvent`. Then post `{"data_label":"<label>"}` to `/gds-seqexec/close-observation`. Each `curl` prints `Success`, and `$S header <label>` shows `VERSEQ  = 'from-seqexec'`.
- **Side effects.** Run `ls "$($S dir)"/data/src "$($S dir)"/data/dest`. `src` is empty and `dest` holds the file.

## Gotchas

- GDS waits for all of `OBS_PREP, OBS_START_ACQ, OBS_END_ACQ, OBS_START_DSET_WRITE, OBS_END_DSET_WRITE, EXT_END_OBS`. Leave one out and it retries (3 x 1s here) and then writes without it. A missing event is still a passing file, so check the log for `missing these events`.
- An existing output name is not overwritten. GDS writes `<name>-1.fits`. Use fresh labels.
- A status item set **after** `OBS_START_ACQ` is not collected. The keyword gets its default (`NOTSET`).
- Ownership/permission post-processing is disabled locally (it needs sudo + `gemdhs`). It is **not verified** here.
- Before the SimplePropertyHolder fix, GDS never started on the dev config (a property key was dropped). If `GDS not started` reappears, the journey fails. Do not edit the config to work around it.
