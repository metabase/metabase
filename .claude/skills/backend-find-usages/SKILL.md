---
name: backend-find-usages
description: Find everything in the Metabase backend that a change can affect, with commands that name what a diff changes (vars, Toucan models, events, Malli schemas, hydration keys) and that follow every use of those names. Use when planning a change to a function, model, event or schema, when reviewing a diff for callers that it breaks, or when looking for what could have caused a regression. Prefer it to grep for "who uses this".
---

# Find backend usages

Three commands, each doing one thing:

| Command | Reads | Writes |
|---|---|---|
| `./bin/mage index-usages` | the source of the working tree | `target/usages.index`, in about 35 seconds |
| `./bin/mage find-usages NAME...` | that file | a line for each place that a change to the names can affect |
| `./bin/mage changed-names BEFORE AFTER` | two commits | the names that differ between them, one on each line |

```bash
./bin/mage index-usages
./bin/mage changed-names $(git merge-base origin/master HEAD) HEAD | xargs ./bin/mage find-usages
```

Nothing makes the index for you. `find-usages` fails when there is none, and warns when the source has changed since it
was written. After that warning the places can be wrong: run `index-usages` again before you rely on them.

Everything comes from the parsed code, so aliases and re-exports (`import-vars`, `import-fns`) are followed, and nothing
is matched by text.

## Names

`find-usages` takes any number of names, of any kind, in full and without an alias. Give all of them in one call.

| What changes | Name to give |
|---|---|
| A function, macro, multimethod, protocol or setting getter | `metabase.segments.models.segment/create-segments!` |
| The columns, hooks or rows of a Toucan model | `:model/Segment` |
| What an event carries, or when it is published | `:event/segment-create` |
| The shape of a registered Malli schema | `:metabase.segments.schema/segment` |
| What a Toucan hydration key gives | `:can_write` |

`changed-names` prints the multimethod for a changed `defmethod`, the protocol method for a changed implementation, the
model for a changed hook or write, and the event for a changed handler. Commit first, since uncommitted changes are not
seen. Tests are left out. So are endpoints, which nothing in the backend calls, and models that are only read: look at
those in the diff.

The usages are those in the working tree, so check out the commit that you ask about before you index it.

## Output

One line for each place, with tab-separated columns: hops from the nearest name, kind, `file:line`, the var it is in (or
the first line of the form, for a `defmethod` or a `defendpoint`), and the name that is used there. The nearest places
and non-test code come first.

| Name | Kinds |
|---|---|
| Var | `use`, `method` of the multimethod, `implement` of the protocol, `quoted` symbol resolved at runtime |
| Model | `read`, `write`, `hook` and `method` that dispatch on it or on one of its traits, `derive`, `other` |
| Event | `publish`, `handle`, `derive`, `other`, `maybe` (publishes a topic that is not written there) |
| Schema | `define`, `use` |
| Hydration key | `define`, `hydrate` |

The walk goes on from each place to what the code there affects, whatever its kind:

- the callers of its function, or of the multimethod or the protocol that it implements
- what uses the schema, or hydrates the key, that it defines
- what uses the model that it is a hook of
- what handles the event that it publishes, and what publishes the event that it handles

It stops after 3 hops and says so. `--hops N` changes that. To see how a far place was reached, look for the name in its
last column among the vars of the nearer places.

## Steps

1. Run `index-usages`.
2. List the names, with `changed-names` for a diff, or by hand when planning a change.
3. Run `find-usages` on all of them. Models such as `:model/Card` and widely used utils give thousands of lines: give
   those `--hops 1`, apart from the others.
4. Open each place at hop 1, tests included, and decide if it still holds. Ask what it assumes about arguments, nil,
   the keys and types of the result, ordering, laziness, the transaction, permissions, and the number of queries.
5. Skim the further hops for `defendpoint`, `defjob` and `deftool` forms. Those are where a change becomes visible. A
   changed endpoint response is a change for API users, whatever the frontend does with it.
6. Report each affected place with `file:line` and why it is or is not a problem. Say what you did not open.

For a regression, run `find-usages` on the broken function and on what it calls. Compare the places found with the
files of the recent commits (`git log -- <file>`).

## What they do not see

Check these by other means, and say so when they matter:

- Code that names a table or a column in Honey SQL or SQL instead of the model: search for the table name.
- Map keys. Nothing follows a key from the function that adds it to the one that reads it.
- What the changed code calls. The walk only goes towards the callers, and through events to their handlers.
- The readers of a model that a place further on writes. Only a model that you name leads to its readers.
- Calls by URL, and registries that look functions up by name, such as the MCP and Metabot tools and HoneySQL's
  `register-fn!`. The path ends at the `defendpoint`, the `deftool` or the registration.
- A method that should exist and does not, as when a driver inherits a default that is wrong for it.
- A setting read by its keyword, as in `(setting/get :site-url)`.
- Models, events and functions that are passed around as values. `other` and `maybe` show where that starts.
- The frontend, migrations, and YAML.
