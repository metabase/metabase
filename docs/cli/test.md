---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb test"
summary: "Manage data tests that check an entity's query."
---

# mb test

Manage data tests that check an entity\'s query.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `transformTests` (v65+, token transforms-testing).

Agent skills:

- `mb skills get data-test`: test a transform, question, model, metric, segment, measure or action

`--id` names the entity under test for `list` and `create`, as &lt;type>:&lt;id>, such as transform:5, the test for `get`, `update`, `delete`, `run` and `runs`, as &lt;type>-test:&lt;id>, such as transform-test:7, and the entity a `coverage` report starts from, as &lt;type>:&lt;id>, such as data-app:1 or card:12. `<type>` is transform, card, segment, measure or action, and for `coverage` any type `mb dependency graph` takes. `create` returns the test\'s numeric `id`; write it as `<type>-test:<id>` for the other commands. No `mb test` command takes a test id as a positional argument; `get-run` takes a run id, not a test id, as one. The commands of an entity under test take its id only as a positional argument, never through `--id`: `mb transform get 5`, `mb card get 12`, `mb segment get 3`. `runs`, `get-run` and `coverage` need `dataTestRuns` (v66+, token transforms-testing). A bare `list` leaves out a type the server is too old to test, and fails on a server that cannot test transforms.

## mb test list

List data tests of every type.

One row per test, with its `test_type` and the id of the entity it tests as `target_id`; `<type>-test:<id>`, with the row\'s `test_type` and `id`, names the test to `get`, `update`, `delete`, `run` and `runs`. Without \--id or \--type, a type the server is too old to test is left out, and a server that cannot test transforms fails the list.

```sh
mb test list [flags]
```

| Flag                 | Description                                                                           |
| -------------------- | ------------------------------------------------------------------------------------- |
| `--id <value>`       | Only the tests of this entity, as &lt;type>:&lt;id>, such as transform:5.             |
| `--type <value>`     | Only tests of this type: transform, card, segment, measure, action.                   |
| `--include-archived` | Also list the tests of archived entities (card, segment, measure, action tests only). |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb test list
mb test list --id transform:5
mb test list --type segment --include-archived --json
```

## mb test get

Get a data test.

Pass \--full for every field. To send it back to `update`, keep `name`, `description`, `now`, `inputs`, `expectations`, and an action test\'s `parameters`; `update` refuses the rest.

```sh
mb test get [flags]
```

| Flag           | Description                                                                                         |
| -------------- | --------------------------------------------------------------------------------------------------- |
| `--id <value>` | Required. The test, as &lt;type>-test:&lt;id>, such as transform-test:7; not a positional argument. |

Examples:

```sh
mb test get --id transform-test:7
mb test get --id card-test:34 --full --json
```

## mb test create

Create a data test from JSON.

The body needs a `name`, the `inputs` standing in for every table the entity reads or modifies, and the `expectations` checked against its output or, for an action, the tables it modified. `now`, an ISO-8601 date-time with an offset such as 2026-10-13T00:00:00Z, fixes the time the entity reads as the current time, except in an action test, which takes none. `now` needs `dataTestFixedClock` (v66+, token transforms-testing) and must lie from 1970-01-01T00:00:01Z to 2038-01-19T03:14:07Z. `now` reaches the entity\'s own query only; input and expectation SQL read the database\'s clock. The server refuses `now` on a test of an entity written in SQL, or built on a question written in SQL (`<type>-test.now-on-native-sql`). `parameters`, an action test\'s alone, are the values it calls its action with. The entity comes from \--id, so the body names no `<type>_id`.

```sh
mb test create [flags]
```

| Flag           | Description                                                                 |
| -------------- | --------------------------------------------------------------------------- |
| `--id <value>` | Required. The entity under test, as &lt;type>:&lt;id>, such as transform:5. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test create --id transform:5 --file test.json
cat test.json | mb test create --id card:12
```

## mb test update

Update a data test from JSON.

Only the fields the body carries are patched; `inputs` and `expectations` replace what is stored; a null `now` puts the test back on the real clock.

```sh
mb test update [flags]
```

| Flag           | Description                                                                                         |
| -------------- | --------------------------------------------------------------------------------------------------- |
| `--id <value>` | Required. The test, as &lt;type>-test:&lt;id>, such as transform-test:7; not a positional argument. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test update --id transform-test:7 --file patch.json
mb test update --id segment-test:2 --body '{"name":"renamed"}'
```

## mb test delete

Delete a data test.

```sh
mb test delete [flags]
```

| Flag           | Description                                                                                         |
| -------------- | --------------------------------------------------------------------------------------------------- |
| `--yes`        | Skip confirmation.                                                                                  |
| `--id <value>` | Required. The test, as &lt;type>-test:&lt;id>, such as transform-test:7; not a positional argument. |

Examples:

```sh
mb test delete --id transform-test:7 --yes
mb test delete --id card-test:34
```

## mb test run

Run a data test.

The run is one synchronous request, so \--timeout bounds the whole of it. The result goes to stdout. A test that does not pass exits 1 and also writes an error to stderr, a `{"ok":false,...}` envelope in JSON output.

```sh
mb test run [flags]
```

| Flag                | Description                                                                                         |
| ------------------- | --------------------------------------------------------------------------------------------------- |
| `--timeout <value>` | Request timeout in ms. Default: `30000`.                                                            |
| `--id <value>`      | Required. The test, as &lt;type>-test:&lt;id>, such as transform-test:7; not a positional argument. |

Examples:

```sh
mb test run --id transform-test:7
mb test run --id card-test:34 --json
mb test run --id card-test:34 --timeout 300000
```

## mb test runs

List the runs of data tests, newest first.

Lists the runs of one test with \--id, or of every test of one type with \--type. A run\'s `status` is `started` while it is in flight, then `passed`, `failed`, `error` or `timeout`. The runs of a deleted test are not listed. Needs `dataTestRuns` (v66+, token transforms-testing).

```sh
mb test runs [flags]
```

| Flag                   | Description                                                                                                                           |
| ---------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| `--limit <value>`      | Max items to return. Default: `20`.                                                                                                   |
| `--id <value>`         | Only the runs of this test, as &lt;type>-test:&lt;id>, such as transform-test:7.                                                      |
| `--type <value>`       | The runs of every test of this type: transform, card, segment, measure, action.                                                       |
| `--statuses <value>`   | Only runs in these states, comma separated: started, passed, failed, error, timeout.                                                  |
| `--start-time <value>` | Only runs that started in this range, a Metabase date filter such as past7days~ (the last 7 days and today) or 2026-11-01~2026-11-30. |
| `--end-time <value>`   | Only runs that ended in this range, in the form \--start-time takes.                                                                  |

Also takes the [list](start.md#list-flags) flags.

Also needs `dataTestRuns` (v66+, token transforms-testing).

Examples:

```sh
mb test runs --id transform-test:7
mb test runs --type card --json
mb test runs --type transform --statuses failed,error --limit 50
mb test runs --type card --start-time past7days~
```

## mb test get-run

Get a data test run by run id, with the result it stored.

The positional id is a RUN id (from `test runs`, or a suite run member\'s `data_test_run_id`), not a test. The caller needs read access to the run\'s test, and the run of a deleted test is not found. `result` holds what each expectation found, or the `message` and `error-code` of the refusal that ended the run. It is null when the run stored none, and for a caller who may not read it. Two kinds of caller may: an admin, and the user who started the run, as long as they may still run the test and see every row of its database. Any other caller gets `can_read_result: false` and cannot tell whether a result was stored. The server cuts each stored string to 1,000 characters. It stores a result over 1,000,000 characters of JSON without its rows, or not at all if it is still too large. By default it clears results after 30 days and later deletes old runs. Needs `dataTestRuns` (v66+, token transforms-testing).

```sh
mb test get-run <id> [flags]
```

| Argument | Description                   |
| -------- | ----------------------------- |
| `<id>`   | Run id (from `mb test runs`). |

Also needs `dataTestRuns` (v66+, token transforms-testing).

Examples:

```sh
mb test get-run 31
mb test get-run 31 --json
```

## mb test coverage

Report every entity a data app or other entity depends on, with its tests and their newest run\'s status.

`--id` names the entity the report starts from, of any type `mb dependency graph` takes, such as `data-app:1`, `dashboard:7` or `card:12`. The report lists that entity, where a test can cover it, and every card (question, model or metric), transform, segment, measure and query action it depends on, directly or through other entities, as `mb dependency graph <type> <id>` finds them, one row in `data` each, with its saved tests and the status of each test\'s newest run. Beside the rows, `scope` names the entity, with a data app\'s slug, and `summary` counts every entity by its `status` and every test by its newest run\'s, over all rows whatever the window, with `by_kind` per kind of entity. `--fields` picks row fields, and `--full` gives each test every field of the saved test as its type\'s test list answers it, its body (`inputs`, `expectations`, `now`, `description`) and its newest run as `last_run` among them. An entity\'s `ref` is what `mb test create --id` takes, and a test\'s `ref` is what `mb test run --id` takes.

Runs no test, and exits 0 whatever the coverage. Lists only what the caller can read. Without Data Studio access the server refuses the test lists, and the command fails. A Python transform is listed like any other, though the server refuses to save a test for it (`unsupported-transform`). The graph is the server\'s dependency analysis, which runs in the background: an entity changed since its last pass can be missing.

```sh
mb test coverage [flags]
```

| Flag           | Description                                                                                       |
| -------------- | ------------------------------------------------------------------------------------------------- |
| `--id <value>` | Required. The entity the report starts from, as &lt;type>:&lt;id>, such as data-app:1 or card:12. |

Also takes the [list](start.md#list-flags) flags.

Also needs `dataTestRuns` (v66+, token transforms-testing) and `dependencyGraph` (token dependencies).

Examples:

```sh
mb test coverage --id data-app:1
mb test coverage --id card:12 --json --full
mb test coverage --id data-app:1 --json --limit 1 --fields ref
```
