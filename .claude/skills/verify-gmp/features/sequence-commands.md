# Sequence commands

The OCS sends sequence commands (TEST, INIT, OBSERVE, ...) with an activity and an optional configuration. GMP forwards them to the instrument, returns the instrument's response, and records the command in its status items.

## Sub-features

- `cmd-send` returns a response for a command and activity.
- `cmd-config` carries `-config key=value` pairs through to the recorded command.
- `cmd-record` updates `gmp:gmp:lastCommand` and `gmp:gmp:currentCommand`.

## How to get to it (user POV)

- The OCS/seqexec sends commands. Locally, `giapi-tester -sc <command> -activity <activity> [-config k=v]`.

## Driving it with giapi-tester

Preconditions:

- Baseline from the README. No instrument process is connected, so the expected response is `NOANSWER`.

- **Send.** Run `TESTER_TIMEOUT=20 $S drive -sc TEST -activity PRESET`. Output `Response Received in <n> [ms]:[NOANSWER]`.
- **With config.** Run `TESTER_TIMEOUT=20 $S drive -sc OBSERVE -activity START -config DATA_LABEL=S20261202S0002.fits`. Output `...[NOANSWER]`.
- **Recorded.** Run `$S drive -get gmp:gmp:lastCommand` and `$S drive -get gmp:gmp:currentCommand`. Values look like `|<id>|TEST|PRESET||` and `|<id>|OBSERVE|START|-config DATA_LABEL=S20261202S0002.fits|`, with ids increasing.

## Gotchas

- `NOANSWER` is correct with no instrument. Proving that an instrument receives the command and that `COMPLETED`/`ACCEPTED` come back needs giapi-glue's `any-command` example on the same broker. That path is **not verified** by this skill.
