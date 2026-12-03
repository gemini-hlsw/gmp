# GMP verification map

This directory is the maintained source for verifying what GMP's clients (OCS/seqexec, instruments, engineering tools) observe. Read this index, then use the matching feature file as the recipe.

## Baseline preconditions

- `S=.claude/skills/verify-gmp/scripts/gmp-verify.sh`, run from the repo root.
- `$S build` ran after the last code change.
- `$S launch` printed `ready:` and `$S doctor` exits 0.
- Never drive a GMP that this run did not launch.

## Driving conventions

- Every client action is a `$S drive <giapi-tester args>` call, so it is recorded in `evidence/transcript.txt`.
- Use data labels and status names unique to the run (e.g. include the date and a counter) so a rerun on the same instance is not confused by earlier state.
- Monitors never exit. Wrap them in a short `TESTER_TIMEOUT`.

## Proof and skip reporting

- Proof = the tester command + its output + a second read of the resulting state (a `-get`, a FITS header, a file listing).
- Name the feature file and sub-feature ID with each claim.
- A path that cannot be reached locally (a real instrument, sudo ownership) is reported as **not verified**, with the reason. It is never covered by a different path.

## Feature entry contract

Each file: H1 title, one paragraph, then exactly `Sub-features`, `How to get to it (user POV)`, `Driving it with giapi-tester`, `Gotchas`.

## Features

- [Status items](./status.md): instruments publish status, clients read it back through the status gateway.
- [GDS FITS keywords](./gds-fits.md): observation events make GDS collect keywords and write them into the FITS file.
- [Sequence commands](./sequence-commands.md): the OCS sends a command; GMP routes it and records it in its status items.
- [Health and heartbeat](./health-heartbeat.md): GMP publishes its own liveness and health.
