---
name: backend-serialization-rules
description: What to do in SerDes when stored data of an exported model changes, so that it still exports, imports, lints and normalizes, files of older releases included. Covers the spec, the external schema, references, old formats and the test corpus. Use when a migration adds, renames or removes a column, when the format of a column or the contents of a JSON column change, when a schema that an exported entity uses changes (MBQL, parameters, visualization settings), or when adding an exported model. Preloaded by every `*-backend-expert` agent.
---

# Serialization rules

An exported entity is a public file format: users keep the files in Git and import them into newer releases. Four
endpoints read or write it, and all of them follow from the spec of the model and its external schema:

- **Export** writes a row as YAML by the spec. It leaves out nil and the `:defaults` of boolean columns. Importing and
  exporting a file gives the same bytes.
- **Import** cuts an entity to the keys its spec reads, decodes it as the REST API decodes a request and checks it
  with the external schema, resolves references and calls the write functions of the model. A column whose key the
  file lacks is reset to the default of its schema, or to nil.
- **Lint** reports every schema error and missing reference without writing. It must never throw on a malformed file.
- **Normalize** rewrites a file as an export after its import would: decoded by the external schema, which fills in what
  an import sets and the file alone determines, without the `:defaults` and unknown keys.

| What | Where |
|---|---|
| Spec: `:schema`, `:copy`, `:skip`, `:transform`, `:defaults`, hooks | `(defmethod serialization/spec :model/X)` in the model file; keys in the docstring of `metabase.serialization.spec` |
| Transforms and dependencies of one model | `<module>/serialization.clj` |
| External schema, `::external-x` | `<module>/schema.clj` |
| Shared walkers: queries, parameters, visualization settings | `metabase.serialization.{mbql,parameters,visualization-settings}` |

## The external schema

- It is the map of properties of the model, the one `::x`, `.create` and `.update` use, inside
  `[:schema {:registry ...}]`. The registry replaces id schemas with portable references:
  `lib.schema.id/external-registry`, or `lib-be.schema/external-registry` when the entity holds a query, a clause or a
  reference to a column.
- So write an id as `::lib.schema.id/table`, never `pos-int?` or `:int`: only a named id schema becomes a reference. Do
  not write an external copy of a schema that differs only in ids.
- It is closed and checks every key. A value that the database can hold but the schema refuses fails the export.
- Anything a file may hold in two forms gets a `:decode/normalize` that turns the older into the current one. A decoder
  returns a value of an unexpected type as it is, for the schema to report: `(cond-> x (string? x) keyword)`.
- A schema called inside a decoder (`mr/validate`) does not see the registry, so it refuses references.
- Import, lint and normalize decode an entity with `mu.decoder/decoder`, the decoder of REST API requests: it drops the
  keys a closed map does not declare, at every level. Every `:import` transform, custom ones included, gets its value
  decoded and checked this way, queries included, with no exceptions. So never strip an unknown key by hand: leave it
  undeclared. A transform that normalizes what it resolved uses `mu.decoder/decoder` too, never `lib/normalize`, which
  keeps undeclared keys.

## References

A column or a JSON value that holds an id needs all three:

1. a transform: `serialization/fk-transform`, `user-transform`, `mbql-transform`, `visualization-settings-transform`...;
2. `:export-dependencies` and `:import-dependencies`, or the import may load it before what it refers to;
3. the id schema, see above.

For an id inside JSON, extend the walker of that JSON with the exact path. Never search a value for things that look like
ids or clauses: user data can hold `["field", 1]`. An id that names nothing on another instance (a cached result, a run)
is dropped on export.

## By change

| Change | Do |
|---|---|
| New column | `:copy`, `:transform` or `:skip`; its property in the external schema, optional unless NOT NULL without a default; `:defaults` for a boolean that is not null |
| New column derived from others, or instance state | `:skip` |
| Renamed column | export the new name; read the old key too (below) |
| Removed column | remove it from the spec and the schema: import, lint and normalize ignore a key the spec does not read. If the data moved elsewhere, read the old key |
| New format of a value, also in JSON | change the property schema and add `:decode/normalize` from the old format. The migration fixes rows, never files |
| New key or clause in JSON | add it to the schema; a walker and dependencies if it holds an id |
| New exported model | spec, `::external-x`, `metabase-enterprise.serialization.v2.models`, then the rows of `backend-model-rules` |
| Column a hook fills in from the row | the same value from the external schema: a `:default` under `:required`, or a `:decode/normalize` `{:leave f}` on the map when it comes from other keys, as the slug of a Collection; `f` also runs in lint, so it must take malformed values |
| New default | a file without the key now means the new default: avoid it |

**Old files.** Every format that a release exported stays importable.

- Same key, other format: `:decode/normalize`. It serves import, lint and normalize at once, so prefer it.
- Other key: a `:transform` with an `:import`, an `:as` with the old key and no `:export`, and a `:before-load` that moves
  the value. See `:dimensions_for_downgrade` in the spec of `:model/Card`.
- The entity as a whole: `:loaded-entities`, which rewrites entities before all else, or leaves out those no longer
  loaded. See the spec of `:model/Table`.
- A query: `::lib-be.schema/maybe-legacy-query`, in the API and in the file, which takes a full MBQL 4 query. Parts of
  one are not supported.

## The test corpus

`test_resources/serialization/`, checked over HTTP by `metabase-enterprise.serialization.corpus-test`. Extend it by hand
with every change above:

| Directory | Holds |
|---|---|
| `import_export/input/` | an export with every value that the schemas take; importing and exporting it gives the same files |
| `lint/input/`, `lint/findings.edn` | a file for every mistake, and the findings of each file |
| `normalize/input/`, `normalize/output/` | files that normalization changes, and the result |
| `older/input/`, `older/output/` | files in formats that an export no longer writes, and the files that importing them adds to an export |
| `refused/input/`, `refused/errors.edn` | files that only an import refuses, and what its log says about each |

A file is named `<entity>_<case>` and sits where an export puts the files of its model. The file at the same path in
`output/` is its result. Keep the corpus small: add to an existing file when the change fits in it, and add a file only
when it does not. All shapes of a query are in one MBQL Card and one native Card, and other models with queries only have
a smoke case, since they share the code. Do the same for other shared parts.

| Change | Files |
|---|---|
| New key or value | `import_export/input/`: in the `_every_key` file of the entity where it has one, or in another if the values exclude each other |
| | `lint/input/`: a wrong value in a `_wrong_values` file, a missing reference in a `_missing_references` file, and their entries in `lint/findings.edn` |
| | `normalize/input/`: a nil or a non-canonical form in a `_nils_and_unknown_keys` file, and the result in `normalize/output/` |
| Old format that stays importable | `older/input/` and `older/output/`, named after the change. Export the input on the previous release rather than writing it |
| Check that only an import makes | `refused/input/` and an entry in `refused/errors.edn` |
| Removed key | remove it from the files of `import_export/` and `lint/`, and keep a file with it in `older/input/` |
| New exported model | all of `import_export/`, `lint/` and `normalize/` |

1. Write the input files, with entity ids of 21 characters that no other file of the corpus has.
2. Run `corpus-test`. It compares whole files, so a failure shows the actual text or findings. Check that they are what
   the change should do, then write them to `output/` or to the EDN file. Never copy a result that you cannot explain.
3. A change of a file in `import_export/input/` or `output/` that you did not intend is a change of the file format.
4. When a value that the schema allows does not import, or comes out different, fix the schema, the transform or the write
   function, not the file.

The tests also import the corpus over files with only the required keys, over files with swapped values, and next to every
broken file. `corpus-test` lists the keys that an import cannot change (`fixed-keys`, `unswapped-keys`), and fails for a
key of an external schema that no file has.

`metabase-enterprise.serialization.api-test` covers what does not depend on the entities: the parameters, permissions,
errors and events of the endpoints, over a few basic rows. Cover everything else with a file of the corpus, not with a
test of a function.

Then run `corpus-test`, `api-test` and `metabase.serialization.spec-test` (every column, default and key is declared).
