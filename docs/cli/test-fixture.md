---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb test-fixture"
summary: "Manage test fixtures — saved input rows for data tests."
---

# mb test-fixture

Manage test fixtures — saved input rows for data tests.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `dataTestFixtures` (v66+, token transforms-testing).

Agent skills:

- `mb skills get data-test`: share input rows between data tests

`--id` is the fixture\'s numeric id, from `mb test-fixture list`. A test names a fixture by its `entity_id` instead: an input `{ "table": { "name": "orders" }, "format": "fixture", "fixture_id": "<entity_id>" }` reads the fixture\'s rows as that table, as if the rows were written in the input. The fixture names no table, so one fixture can stand in for different tables in different tests. Test fixtures need `dataTestFixtures` (v66+, token transforms-testing).

## mb test-fixture list

List test fixtures.

Fixtures are listed in name order. JSON gives each fixture\'s `entity_id`, which a test input names as `fixture_id`, and its `columns`; `--full` adds the `rows`.

```sh
mb test-fixture list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb test-fixture list
mb test-fixture list --json
```

## mb test-fixture get

Get a test fixture by id.

JSON gives the fixture\'s `entity_id`, which a test input names as `fixture_id`, and its `columns`; `--full` adds its `rows`, in text as in JSON. Without `--full`, the text table gives the number of columns, not the columns.

```sh
mb test-fixture get [flags]
```

| Flag           | Description                |
| -------------- | -------------------------- |
| `--id <value>` | Required. Test fixture id. |

Examples:

```sh
mb test-fixture get --id 3
mb test-fixture get --id 3 --full --json
```

## mb test-fixture create

Create a test fixture from JSON.

The JSON body needs a unique `name`, the `columns` (each a `name` and the `cast_type` its cells are cast to) and the `rows`, each an object keyed by exactly the declared column names: the server refuses a row with a missing or extra key. `format` is optional and only `rows`. The body is closed at every level. The fixture\'s `entity_id` is what a test input names as `fixture_id`. A `cast_type` is a `CAST` target of the database the test runs on, as in a `rows` input. The server refuses every fixture call with a 403 when the caller has no Data Studio access, and every fixture write when remote sync keeps synced content read-only.

```sh
mb test-fixture create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test-fixture create --file fixture.json
mb test-fixture create --body '{"name":"two orders","columns":[{"name":"id","cast_type":"INTEGER"}],"rows":[{"id":1},{"id":2}]}'
```

## mb test-fixture update

Update a test fixture from JSON.

Only the fields the body carries are patched; `columns` and `rows` each replace the stored list. The server refuses an update that leaves a row without exactly the fixture\'s columns, so change both together when you rename, add or remove a column. It doesn\'t check the tests that use the fixture: a test that the new rows no longer fit is refused when it runs. The body is closed at every level. The server refuses every fixture call with a 403 when the caller has no Data Studio access, and every fixture write when remote sync keeps synced content read-only.

```sh
mb test-fixture update [flags]
```

| Flag           | Description                |
| -------------- | -------------------------- |
| `--id <value>` | Required. Test fixture id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb test-fixture update --id 3 --file fixture.json
mb test-fixture update --id 3 --body '{"rows":[{"id":1},{"id":2},{"id":3}]}'
```

## mb test-fixture delete

Delete a test fixture by id.

The server refuses to delete a fixture while any saved test has an input that names it, with a 400 that names the tests you can read and counts the others (an instance with `hide-stacktraces` on answers only \"Something went wrong\"): change those inputs, or delete the tests, first. The server refuses every fixture call with a 403 when the caller has no Data Studio access, and every fixture write when remote sync keeps synced content read-only.

```sh
mb test-fixture delete [flags]
```

| Flag           | Description                |
| -------------- | -------------------------- |
| `--yes`        | Skip confirmation.         |
| `--id <value>` | Required. Test fixture id. |

Examples:

```sh
mb test-fixture delete --id 3 --yes
mb test-fixture delete --id 3
```
