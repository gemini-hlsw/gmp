---
name: verify-gmp
description: Launch a real GMP (Gemini Master Process) from this checkout and drive it over JMS with the giapi-tester CLI, the same way the OCS and instruments do, to prove status, sequence-command, heartbeat/health and GDS FITS-keyword behavior end to end. Use after changing anything under gmp-*, giapi-*, gds, jms-* or gmp-main, or when asked to show that GMP actually works.
---

# verify-gmp

GMP has no UI. Its users are the OCS/seqexec and instruments, and they talk to it over JMS on the ActiveMQ broker at `tcp://localhost:61616`. The `giapi-tester` CLI speaks that protocol, so it is the harness. GDS output (FITS files with headers) is the other observable surface.

Everything goes through one helper, run from the repo root:

```bash
S=.claude/skills/verify-gmp/scripts/gmp-verify.sh
```

| Command | What it does |
| --- | --- |
| `$S build` | `mvn install` gmp-main + giapi-tester (and their deps), writes the runtime classpath |
| `$S launch [run-id]` | Starts GMP in a fresh run dir, blocks until it is usable |
| `$S doctor` | Read-only health check of the current run (exit 0 = drivable) |
| `$S drive <tester args>` | Runs `giapi-tester` and appends command + output + exit code to the transcript |
| `$S fits <label>` | Writes a minimal valid FITS file where GDS expects its input |
| `$S events <label>` | Sends the full observation event sequence for `<label>` |
| `$S header <label>` | Prints the GDS output header and saves it as evidence |
| `$S stop` | Stops the JVM it started, keeps evidence, deletes scratch config and data |
| `$S dir` | Prints the current run dir |

## Launch

1. `$S build`. Always run it after editing code. The launch classpath points at jars **installed in `~/.m2`**, so skipping this runs stale code. With the Maven build cache it takes seconds when nothing changed.
2. `$S launch`. It:
   - refuses to start if any of ports `61616 61613 2098 2099 8088` is already held (another GMP, or the user's own);
   - creates `~/.cache/verify-gmp/runs/<run-id>/` (override the root with `VERIFY_GMP_HOME`) with `conf/` (a copy of `src/main/config` plus verification overrides), `logs/`, `data/src`, `data/dest`, `evidence/`;
   - starts `edu.gemini.aspen.gmp.main.GmpMain` with `java` directly, pid in `gmp.pid`;
   - waits for `GMP started` in `logs/gmp.log`, then for a status set/get round trip through the broker. It prints `ready: <dir>` only when that round trip works. Typical time: under 20s.

Verification overrides, all scoped to the run dir and never written to the repo:

- DHS data paths point at `data/src` (GDS input) and `data/dest` (GDS output).
- GDS reads `conf/gds-keywords-verify.conf`, four keywords: `SIMPLE` (INSTRUMENT), `VERCONST` (CONSTANT `VERIFIED`), `VERSTAT` (STATUS item `verify:filter`, mandatory), `VERSEQ` (SEQEXEC, default `NOSEQ`).
- `fits.setOwner` and `fits.setPermissions` are off. Production runs them with `sudo` as user `gemdhs`, so local runs cannot. **Ownership and permission post-processing are not verified by this skill.**
- GDS retry sleeps drop to 1 second so runs are fast.

Teardown is `$S stop`.

## Doctor

Run `$S doctor` first whenever anything looks off. It checks, read-only:

- the JVM in `gmp.pid` is alive;
- **that same pid** owns port 61616 (otherwise the tester is talking to someone else's GMP);
- the log contains `GMP started`;
- the status gateway answers a `-get verify:ready`.

Any `FAIL` line means do not drive this instance. Read `$( $S dir )/logs/gmp.log`, then `$S stop` and relaunch.

## Drive

Every action goes through `$S drive <giapi-tester args>`. Exact flags (from `giapi-tester '-?'`; quote `-?` in zsh):

- Status: `-set <name> -type STRING|INTEGER|DOUBLE|FLOAT -value <v>`, `-get <name>`, `-names`, `-getAllStatus`, `-monitor <name>`
- Sequence commands: `-sc <TEST|INIT|OBSERVE|APPLY|...> -activity <PRESET|START|PRESET_START|CANCEL> [-config key=value]`
- Observation events: `-sendObsEvent <OBS_PREP|...|EXT_END_OBS> -dataLabel <label>`, `-obsEvents` (monitor)
- `-h <host>` exists, but the **port is hardcoded to 61616**.

Each call has a deadline of `TESTER_TIMEOUT` seconds (default 30), because some operations wait forever. Monitors (`-monitor`, `-obsEvents`, `-fileEvents`) never exit on their own, so run them with a short `TESTER_TIMEOUT`.

Status item names: GMP's own items carry the `Top` prefix twice, e.g. `gmp:gmp:health`, `gmp:gmp:heartbeat`, `gmp:gmp:lastCommand`. Items you set keep the name you give.

Feature recipes live in [features/README.md](features/README.md). Use the feature file, not memory.

## Evidence

Everything lands in `<run dir>/evidence/`, which `stop` never deletes:

- `transcript.txt`: every `drive` call with its command, output and `[exit N]`.
- `<label>.header.txt`: the header cards GDS wrote (from `$S header`).
- On `stop`: copies of `gmp.log`, `stdout.log` and every GDS output FITS file.

Proof standards:

- Drive the real JMS path with the tester. Never call `GmpApp` internals or test-only setters.
- Capture the action **and** a second, independent read of the result: set, then `-get`; send events, then read the FITS header, not just the log line.
- Check side effects: the output FITS exists in `data/dest`, the input in `data/src` is **gone** (`fits.deleteOriginal=true`), and status items have fresh timestamps.
- No instrument runs locally. Sequence commands return `NOANSWER`, which is the correct result here, not a failure. Proving that an instrument receives a command needs the giapi-glue `any-command` example (see README.md), which this skill does not cover.

## Cleanup

`$S stop`: TERM to the pid in `gmp.pid` (KILL after 30s), copy logs and GDS output into `evidence/`, delete `conf/` and `data/`, remove the `current` link. Run it after every attempt, including failed ones.

Never kill by process name (`pkill java` would hit the user's IDE and Maven daemons). If `stop` reports nothing but port 61616 is still held, find the holder with `lsof -nP -iTCP:61616 -sTCP:LISTEN`. Kill it only if its command line contains `-Dconf.base=$HOME/.cache/verify-gmp/runs/`. Otherwise it belongs to the user, so stop and ask.

## Isolation

Only **one GMP per machine** can be verified, because the tester is hardwired to port 61616 and the broker, JMX, STOMP and GDS ports are fixed. `launch` refuses rather than double-drive. If the user already runs GMP (`mvn -pl gmp-main exec:java`), ask before stopping it.

## Gotchas

- Port 7000 is taken on macOS by AirPlay (ControlCenter). Only the Scorpio ISD uses it, and it is not in the default config.
- Startup logs `Cannot build ... without its required properties` warnings for components the default config leaves incomplete. That is expected. `ERROR` lines about GDS are not expected: `GDS not started due to bad configuration` means the GDS journey cannot pass.
- The JMS provider connects asynchronously after `GMP started`. That is why `launch` waits for a round trip instead of trusting the log line.
