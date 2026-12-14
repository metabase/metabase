---
name: backend-find-usages
description: Find everything in the Metabase backend that a change can affect, with commands that name the vars, Toucan models, events and Malli schemas that a diff changes and commands that find every use of them. Use when planning a change to a function, model, event or schema, when reviewing a diff for callers that it breaks, or when looking for what could have caused a regression. Prefer it to grep for "who uses this".
---

# Find backend usages

Backend code connects in four ways, and each has a command. Run every command that fits: a function that writes a
model and publishes an event needs three of them.

| What changes | Find its usages | Name to give |
|---|---|---|
| A function, macro, multimethod, protocol or setting getter | `./bin/mage find-var-usages` | `metabase.segments.models.segment/create-segments!` |
| The columns, hooks or rows of a Toucan model | `./bin/mage find-model-usages` | `:model/Segment` |
| What an event carries, or when it is published | `./bin/mage find-event-usages` | `:event/segment-create` |
| The shape of a registered Malli schema | `./bin/mage find-schema-usages` | `:metabase.segments.schema/segment` |

Each command takes any number of names. Give every changed name in one call, because loading the index is most of the
time: about 35 seconds after a source change, and 3 seconds after that.

Names are full, with the namespace and no alias. The commands read the parsed code of the working tree, so they follow
aliases and re-exports (`import-vars`, `import-fns`), and never match by text.

For a diff, four more commands print those names, one on each line: `changed-vars`, `changed-models`,
`changed-events` and `changed-schemas`. Each takes the commit before the change and the commit after it. Commit first,
since uncommitted changes are not seen. Tests are left out.

```bash
base=$(git merge-base origin/master HEAD)
./bin/mage find-var-usages $(./bin/mage changed-vars $base HEAD)
./bin/mage find-model-usages $(./bin/mage changed-models $base HEAD)
```

`changed-vars` prints the multimethod for a changed `defmethod`, and the protocol method for a changed implementation.
The usages are those in the working tree, so check out the commit that you ask about.

## Output

One line for each place, with tab-separated columns: hops, kind, `file:line`, the var it is in (or the first line of
the form, for a `defmethod` or a `defendpoint`), and what it uses. The nearest places and non-test code come first.

| Command | Kinds |
|---|---|
| `find-var-usages` | `use`, `method` of the multimethod, `implement` of the protocol, `quoted` symbol resolved at runtime |
| `find-model-usages` | `read`, `write`, `hook` (also those of its traits), `method` that dispatches on it, `other` |
| `find-event-usages` | `publish`, `handle`, `derive`, `other`, `maybe` (publishes a topic that is not written there) |
| `find-schema-usages` | `define`, `use` |

`find-var-usages` and `find-schema-usages` go on through what uses each place, with no limit. `--hops N` stops earlier.

## Steps

1. List the names, with the `changed-*` commands for a diff, or by hand when planning a change.
2. Run the `find-*-usages` command of each type on all of them. A common name, such as a widely used util, gives
   thousands of lines: start it with `--hops 1`.
3. Go on by hand where a path changes kind:
   - A place in a `defmethod` runs through its multimethod. Run `find-var-usages` on that multimethod.
   - A place that publishes an event reaches its handlers. Run `find-event-usages`.
   - A read or write in a function reaches the callers of that function. Run `find-var-usages` on it.
4. Open each place at hop 1, tests included, and decide if it still holds. Ask what it assumes about arguments, nil,
   the keys and types of the result, ordering, laziness, the transaction, permissions, and the number of queries.
5. Skim the further hops for `defendpoint`, `defjob` and `deftool` forms. Those are where a change becomes visible. A
   changed endpoint response is a change for API users, whatever the frontend does with it.
6. Report each affected place with `file:line` and why it is or is not a problem. Say what you did not open.

For a regression, run the commands on the broken function and on what it calls. Compare the places found with the
files of the recent commits (`git log -- <file>`).

## What they do not see

Check these by other means, and say so when they matter:

- Code that names a table or a column in Honey SQL or SQL instead of the model: search for the table name.
- Map keys. No command follows a key from the function that adds it to the one that reads it.
- A setting read by its keyword, as in `(setting/get :site-url)`.
- Models, events and functions that are passed around as values. `other` and `maybe` show where that starts.
- The frontend, migrations, and YAML.
