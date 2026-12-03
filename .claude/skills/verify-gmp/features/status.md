# Status items

Instruments publish status items over JMS. GMP stores them in its status database, and clients read single items, all names, or all items back through the status gateway.

## Sub-features

- `status-set` publishes a typed status item.
- `status-get` reads one item back with its value and timestamp.
- `status-names` lists every registered status name.
- `status-all` returns every item with its value.

## How to get to it (user POV)

- An instrument publishes through giapi-glue. Locally, `giapi-tester -set`.
- An engineering client reads with `giapi-tester -get`, `-names`, `-getAllStatus`.

## Driving it with giapi-tester

Preconditions:

- Baseline from the README. Pick a fresh name, e.g. `verify:status1`.

- **Publish.** Run `$S drive -set verify:status1 -type INTEGER -value 42`. Exit 0, no output.
- **Read back.** Run `$S drive -get verify:status1`. Output `Status Value: StatusItem{name='verify:status1', value=42, timestamp=<now>}`.
- **Listed.** Run `$S drive -names`. Output under `Registered status names:` includes `verify:status1`.
- **All items.** Run `$S drive -getAllStatus`. Output includes `verify:status1` with value `42`.
- **Update.** Run `$S drive -set verify:status1 -type INTEGER -value 43`, then `-get`. The value is `43` and the timestamp is later.

## Gotchas

- `-get` of an unknown name prints `No information found for <name>` and still exits 0. Assert on the output, not the exit code.
- `launch` itself sets `verify:ready`, so it always appears in `-names`.
- Alarm types need `-severity` and `-cause`. Plain types must not have them, or the tester refuses.
