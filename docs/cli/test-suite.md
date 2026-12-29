---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb test-suite"
summary: "Manage test suites — sets of data tests run together."
---

# mb test-suite

Manage test suites — sets of data tests run together.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `testSuites` (v66+, token transforms-testing).

Agent skills:

- `mb skills get data-test`: build and run test suites, and write the tests they run

`--id` is the suite\'s numeric id, from `mb test-suite list`. A member names its test by `test_type` and `test_id`, the two parts of the `<type>-test:<id>` that `mb test` takes: transform-test:7 is `{"test_type":"transform","test_id":7}`. A member can name its test by `test_type` and `test_entity_id` instead. Test suites need `testSuites` (v66+, token transforms-testing).

## mb test-suite list

List test suites.

Suites are listed in name order.

```sh
mb test-suite list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb test-suite list
mb test-suite list --json
```

## mb test-suite get

Get a test suite by id.

`members` lists the tests the suite runs, in order; the text table shows only their count. A member\'s `status` is `readable`, `unreadable` when you cannot read its test, or `missing` when this instance lacks the test; only a `readable` member has `test_id` and `name`.

```sh
mb test-suite get [flags]
```

| Flag           | Description              |
| -------------- | ------------------------ |
| `--id <value>` | Required. Test suite id. |

Examples:

```sh
mb test-suite get --id 5
mb test-suite get --id 5 --full --json
```

## mb test-suite create

Create a test suite from JSON.

The JSON body needs a `name` and the `members` the suite runs, in order. Each member is a `test_type` (`transform`, `card`, `segment`, `measure` or `action`) and exactly one of `test_id` or `test_entity_id`, such as `{ "test_type": "card", "test_id": 34 }`; a test can be in a suite at most once, and the caller must be able to read it. `description` is optional. The body is closed at every level. On an instance where remote sync keeps synced content read-only, the server refuses every suite write with a plain 400 that carries no error code.

```sh
mb test-suite create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test-suite create --file suite.json
mb test-suite create --body '{"name":"nightly","members":[{"test_type":"card","test_id":34}]}'
```

## mb test-suite update

Update a test suite from JSON.

Only the fields the body carries are patched; `members` replaces every member, in the order given, rather than merging into them. Each member is a `test_type` and exactly one of `test_id` or `test_entity_id`, naming a test the caller can read, except that a current member the caller cannot read, or whose test is missing, is kept when named by `test_type` and `test_entity_id`. `members: []` removes every member, so it asks for confirmation on a terminal; pass `--yes` to skip it, which a non-interactive run must. The body is closed at every level. On an instance where remote sync keeps synced content read-only, the server refuses every suite write with a plain 400 that carries no error code.

```sh
mb test-suite update [flags]
```

| Flag           | Description                                                                     |
| -------------- | ------------------------------------------------------------------------------- |
| `--yes`        | Skip the confirmation that `members: []`, which removes every member, asks for. |
| `--id <value>` | Required. Test suite id.                                                        |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test-suite update --id 5 --file suite.json
mb test-suite update --id 5 --body '{"name":"renamed"}'
mb test-suite update --id 5 --body '{"members":[{"test_type":"transform","test_entity_id":"x8Gq1V2nYk3bJ0p9aLrTe"}]}'
```

## mb test-suite delete

Delete a test suite by id.

Deleting a suite keeps the tests in it. On an instance where remote sync keeps synced content read-only, the server refuses every suite write with a plain 400 that carries no error code.

```sh
mb test-suite delete [flags]
```

| Flag           | Description              |
| -------------- | ------------------------ |
| `--yes`        | Skip confirmation.       |
| `--id <value>` | Required. Test suite id. |

Examples:

```sh
mb test-suite delete --id 5 --yes
mb test-suite delete --id 5
```

## mb test-suite run

Run every test in a test suite.

Runs the suite\'s members in order, each as its own test run would run it, in one synchronous request that the server records as a run, so \--timeout bounds the whole of it. Each member reports `passed`, `failed`, `refused` (its own run would have been refused), `error`, `forbidden` (you may not run it) or `missing` (the test, or what it tests, is gone). The suite passes only when every member passed; a suite that failed, or that the server timed out, exits 1, also when its report is over \--max-bytes and is not printed. The report goes to stdout; a suite that does not pass also writes an error to stderr, a `{"ok":false,...}` envelope in JSON output. \--json reports each member\'s outcome, with its test\'s result when it passed or failed.

```sh
mb test-suite run [flags]
```

| Flag                | Description                              |
| ------------------- | ---------------------------------------- |
| `--timeout <value>` | Request timeout in ms. Default: `30000`. |
| `--id <value>`      | Required. Test suite id.                 |

Examples:

```sh
mb test-suite run --id 5
mb test-suite run --id 5 --json
```

## mb test-suite runs

List the runs of a test suite.

Runs are listed newest first. Pass \--full for each run\'s member outcomes: every member\'s `status` is shown, but never its test\'s id, name or result, and its `error` only when the test exists, you may run it, and you are an admin or started the suite run. A run\'s `members` is null while it is started, and stays null when it ends in `error`, or in `timeout` because the process running it stopped.

```sh
mb test-suite runs [flags]
```

| Flag           | Description              |
| -------------- | ------------------------ |
| `--id <value>` | Required. Test suite id. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb test-suite runs --id 5
mb test-suite runs --id 5 --limit 10 --json
mb test-suite runs --id 5 --full --json
```
