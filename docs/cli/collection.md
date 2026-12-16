---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb collection"
summary: "Manage Metabase collections."
---

# mb collection

Manage Metabase collections.

Every command on this page takes the [profile](start.md#profile-flags) and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get core`: collection ref forms and the transforms namespace

`mb collection list` includes the virtual root collection, **Our analytics**, whose id is the string `"root"`, beside the numeric ids of the others.

Setting or clearing `authority_level` (`"official"`) needs an admin and the Official Collections feature; without the feature, the server answers 402. Sending the value the collection already has changes nothing, and works on any instance.

Collections are the folders that hold cards, dashboards, and other collections. Official collections need a Pro or Enterprise plan.

## mb collection list

List collections.

`--filter archived` lists the archived collections and the trash, and `--filter personal` only personal collections; neither includes the root collection. Every preset includes the Library collections that match it.

```sh
mb collection list [flags]
```

| Flag                  | Description                                                                                                                                                           |
| --------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `--filter <value>`    | Filter preset: all\|archived\|personal. Default: `all`.                                                                                                               |
| `--namespace <value>` | List one namespace\'s collections: transforms\|snippets\|analytics\|shared-tenant-collection\|tenant-specific\|data-apps\|data-actions (omit for normal collections). |

Also takes the [output](start.md#output-flags) and [list](start.md#list-flags) flags.

Examples:

```sh
mb collection list
mb collection list --json
mb collection list --filter archived --json
mb collection list --namespace transforms --json
```

## mb collection get

Get a collection by id.

The root collection is virtual: its response leaves out `archived`, `description`, `location` and `type` rather than sending them as `null`.

```sh
mb collection get <id> [flags]
```

| Argument | Description                                                       |
| -------- | ----------------------------------------------------------------- |
| `<id>`   | Collection id, 21-char entity id, or one of: \"root\", \"trash\". |

Also takes the [output](start.md#output-flags) flags.

Examples:

```sh
mb collection get 4
mb collection get root --json
mb collection get trash --json
mb collection get voo1If9y8Sld0lXej6xl0 --json
```

## mb collection items

List items inside a collection.

The items under `root` carry `collection_id: null`.

```sh
mb collection items <id> [flags]
```

| Argument or flag         | Description                                                                                                                                                  |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `<id>`                   | Collection id, 21-char entity id, or one of: \"root\", \"trash\".                                                                                            |
| `-m, --models <value>`   | Comma-separated model filter: card,dataset,metric,dashboard,snippet,collection,document,exploration,table,transform,measure,pulse,timeline,action,no_models. |
| `--archived`             | Return archived items instead of unarchived.                                                                                                                 |
| `--pinned-state <value>` | Pinned filter: all\|is_pinned\|is_not_pinned.                                                                                                                |

Also takes the [output](start.md#output-flags) and [list](start.md#list-flags) flags.

Examples:

```sh
mb collection items 4
mb collection items root --json
mb collection items trash --json
mb collection items 4 --models card,dashboard --json
mb collection items 4 --pinned-state is_pinned --json
```

## mb collection tree

Fetch the collection hierarchy as a nested tree (JSON only).

On a terminal, pass `--json`: there the default `auto` format resolves to text, which this command refuses (exit 2).

```sh
mb collection tree [flags]
```

| Flag                | Description                                                            |
| ------------------- | ---------------------------------------------------------------------- |
| `--include-library` | Include the Library collections, which the tree leaves out by default. |

Also takes the [format](start.md#format-flags) flags.

Examples:

```sh
mb collection tree --json
mb collection tree --include-library --json
```

## mb collection create

Create a collection from a JSON spec.

Body keys: `name` (required), `description`, `parent_id`, `authority_level`, `namespace`. Most collections use the default namespace (omit it). Pass `namespace: "transforms"` (or `--namespace transforms`) to create the kind of collection a transform\'s `collection_id` can point at — a regular collection is rejected there.

For the top level, omit `parent_id` or pass `null`.

```sh
mb collection create [flags]
```

| Flag                  | Description                                                                                                                                               |
| --------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `--namespace <value>` | Collection namespace: transforms\|snippets\|analytics\|shared-tenant-collection\|tenant-specific\|data-apps\|data-actions (omit for a normal collection). |

Also takes the [output](start.md#output-flags) and [body](start.md#body-flags) flags.

Examples:

```sh
cat collection.json | mb collection create
mb collection create --file collection.json
mb collection create --body '{"name":"My Collection","parent_id":4}'
mb collection create --body '{"name":"ETL"}' --namespace transforms
```

## mb collection update

Rename, describe, move, trash, or restore a collection by id (partial).

Patches only what you send: `--name`, `--description` or `--clear-description`, `--parent-id` (`root` moves it to the top level), `--archived true|false`, or a JSON body with any of `name`, `description`, `parent_id`, `authority_level`, `archived`; flags and a body can\'t be combined (exit 2). A patch that leaves `archived` out keeps the collection\'s stored state on every server: one with `collectionUpdateAbsentArchivedRestores` (up to v65) reads an absent `archived` as false, so there the collection is read first and its current state sent, while a newer one keeps it itself. An archived collection stays archived unless you pass `--archived false`. The server ignores `parent_id` in a request that trashes a collection, so moving and trashing a live collection together is sent as the move and then the trash. A collection enters the Trash only by being trashed, so a `--parent-id` that names the Trash (looked up with one more request whenever `--parent-id` is a collection id) is read as the trash alone with `--archived true` and refused otherwise. Setting `authority_level` needs admin and the Official Collections feature. Takes the integer id only; `root`, `trash`, and entity ids are refused.

If the trash fails after the move, the error says the collection moved but isn\'t in the Trash. In a body, `description: null` clears the description and `parent_id: null` moves the collection to the top level.

```sh
mb collection update <id> [flags]
```

| Argument or flag        | Description                                                           |
| ----------------------- | --------------------------------------------------------------------- |
| `<id>`                  | Collection id.                                                        |
| `--name <value>`        | New name; a blank one is refused.                                     |
| `--description <value>` | New description; a blank one is refused.                              |
| `--clear-description`   | Remove the description. Can\'t be used with `--description`.          |
| `--parent-id <value>`   | Collection to move it under, or \'root\' for the top level.           |
| `--archived <value>`    | true moves it to the trash, false restores it (default: leave as is). |

Also takes the [output](start.md#output-flags) and [body](start.md#body-flags) flags.

Examples:

```sh
mb collection update 4 --name "Marketing"
mb collection update 4 --description "Campaign reporting" --parent-id 2
mb collection update 4 --parent-id root
mb collection update 4 --clear-description
mb collection update 4 --archived false
mb collection update 4 --body '{"parent_id":null,"authority_level":"official"}'
mb collection update 4 --file patch.json --json
```

## mb collection archive

Archive (soft-delete) a collection by id.

Takes the integer id only; `root`, `trash`, and entity ids are refused.

Moves the collection to the trash, where `collection list --filter archived` lists it; `mb collection update <id> --archived false` restores it.

```sh
mb collection archive <id> [flags]
```

| Argument | Description    |
| -------- | -------------- |
| `<id>`   | Collection id. |

Also takes the [output](start.md#output-flags) flags.

Examples:

```sh
mb collection archive 4
mb collection archive 4 --json
```
