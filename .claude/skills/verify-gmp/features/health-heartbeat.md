# Health and heartbeat

GMP publishes its own health (GOOD/WARNING/BAD) and a heartbeat counter as status items. Operators and the OCS use them to see that GMP is alive.

## Sub-features

- `health` reports `gmp:gmp:health`.
- `heartbeat` ticks `gmp:gmp:heartbeat` about once a second.

## How to get to it (user POV)

- An engineering client reads the items with `giapi-tester -get`. The EPICS heartbeat channel exists too, but no `caget` is assumed here.

## Driving it with giapi-tester

Preconditions:

- Baseline from the README.

- **Health.** Run `$S drive -get gmp:gmp:health`. Output `HealthStatusItem{name='gmp:gmp:health', value=GOOD, ...}`.
- **Heartbeat ticks.** Run `$S drive -get gmp:gmp:heartbeat`, then `sleep 5`, then the same command again. The second value is larger by about 5, and its timestamp is later.

## Gotchas

- The names carry the `gmp` Top prefix twice. `gmp:health` returns `No information found`.
- `Heartbeat` has `sendJms=false` in the dev config, but the item still updates in the status database, which is what `-get` reads.
