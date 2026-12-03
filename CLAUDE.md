# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

GMP (Gemini Master Process) is the middleware layer between the Gemini Observatory's sequencer (OCS/seqexec) and instruments. It is a plain Java application (OSGi/Felix was removed; see `docs/adr/0001-remove-osgi.md`) that coordinates instrument commands, EPICS channel access, FITS keyword collection (GDS), and status monitoring via JMS (ActiveMQ).

The two primary subsystems are:
- **GMP** — routes sequence commands from the OCS to instruments over JMS, manages EPICS access, status, and heartbeats
- **GDS** (Gemini Data System) — collects FITS header keywords at observation events and writes them into FITS files

The codebase is mixed Java/Scala. GIAPI and GMP core are Java; GDS and the other Scala modules are Scala 3.3 LTS (see `docs/adr/0002-scala-3.md`).

Stage 2 of the OSGi removal is complete: the app boots through the `gmp-main` composition root. Stage 3 moved the build to JDK 25 — see `docs/adr/0001-remove-osgi.md`.

## Build System

Maven multi-module project. Requires **Java 25** and **Maven 3.9+**.

With Nix, `direnv allow` sets up the correct JDK 25, Maven and `mvnd` (Maven daemon) automatically via `flake.nix`.

`.mvn/` enables parallel builds (`-T1C`) and the Maven Build Cache Extension, which restores unchanged modules from `~/.m2/build-cache`. Its config tracks `*.scala` sources and test-skip flags; keep both when editing it, or stale builds get restored. Bypass with `-Dmaven.build.cache.enabled=false` (the release workflow does).

```bash
# Full build with tests
mvn clean install

# Skip tests
mvn -DskipTests install

# Single module
cd gmp-commands && mvn install

# Production distribution (tar.gz + RPM)
mvn -Pproduction clean install

# Instrument-specific distribution (e.g. GPI)
mvn -Pgpi,production clean install
```

## Running

```bash
# Launch GMP (composition root in gmp-main)
mvn -pl gmp-main exec:java

# Logs
logs/gmp.log
```

## Testing

Unit tests follow the `*Test.java` naming convention; integration tests end in `*IT.java`.

```bash
# Unit tests only
mvn test

# Unit and integration tests (failsafe is bound to the verify phase)
mvn install

# Single integration test
mvn -Dit.test=EpicsStatusServiceIT -pl gmp-epics-status-service verify
```

## Architecture

### Module Groups

| Prefix | Purpose |
|--------|---------|
| `giapi-*` | GIAPI public API — commands, status, observation events, file events |
| `gmp-*` | GMP server — command routing, EPICS access, status gateway, heartbeat |
| `gds`, `gds-config-validator` | GDS — FITS keyword collection pipeline (a single module) |
| `epics-*` | EPICS Channel Access service and heartbeat |
| `jms-*` | JMS broker (ActiveMQ) and provider bundles |
| `cas` / `casdb` | Channel Access Server (CAS) for simulator/testing |
| `gmp-main` | Composition root, config loader, JUL-to-logback bridge, end-to-end test |
| `distribution` | Assembly plugin config to produce the deployable tar.gz/RPM |
| `instances/` | Instrument-specific config overrides (`gpi/`, `ghost/`, `igrins2/`, `scorpio/`) |

### Key Interfaces

- `giapi/CommandSender` — sends sequence commands from OCS to instrument handlers
- `giapi/StatusItem` — typed status values published over JMS
- `gds/KeywordConfigurationItem` (Scala) — one row of the GDS keyword config file, maps observation event + FITS keyword to a data source (EPICS channel, instrument status, constant, property)
- `gds/KeywordCollector` — the four collectors (EPICS, status, property, constant) constructed directly in gds `Main.run`

### Wiring

All components are constructed in dependency order by the hand-written composition root `gmp-main` (`GmpApp` in `GmpMain.scala`). Service configuration lives in `src/main/config/services/*.cfg` files, named after the fully-qualified class and read once at startup (changing config requires a restart). Instrument-specific overrides live under `instances/<instrument>/src/main/config/`. A component whose `.cfg` file is absent is skipped.

### GDS Data Flow

All steps live inside the single `gds` module. See `docs/gds.md` for the full flow and observation states.

1. The instrument sends an observation event (e.g. `OBS_START_ACQ`) through giapi-glue over JMS
2. The observation event handler receives it and triggers the GDS pipeline
3. The observation manager collects values for the event through the fixed list of `KeywordCollector`s
4. Each collector fetches its value (EPICS, status item, constant, etc.) and returns a `CollectedKeyword`
5. `FitsFileProcessor` writes collected values into the FITS file
6. Post-processing policies (ownership, permissions) are applied

### JMS Topics

- `edu.gemini.aspen.giapi.status` — instrument status items
- `edu.gemini.aspen.giapi.commands` — sequence commands
- `edu.gemini.aspen.giapi.data.obsevents` — observation events

## Release

```bash
# Dry run first
mvn release:clean release:prepare -DdryRun=true

# Actual release
mvn release:prepare
mvn release:perform
```

Releases are tagged `v*` and CI publishes the RPM and tar.gz via GitHub Actions.
