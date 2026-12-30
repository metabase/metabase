---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb data-app"
summary: "Manage data apps."
---

# mb data-app

Manage data apps.

Agent skills:

- `mb skills get data-app`: create, preview, build and publish a data app
- `mb skills get data-app-ui`: the app\'s UI: sandbox, layout, theme, charts, pages
- `mb skills get data-app-data`: the questions a data app runs, and its read hooks
- `mb skills get data-app-filters`: filter controls and date ranges
- `mb skills get data-app-actions`: writes: actions, forms and refresh
- `mb skills get data-app-testing`: unit tests with mocked queries and actions, and e2e tests

A data app is a React app built into one JavaScript bundle, which Metabase serves in a sandbox at `/apps/<slug>`. It lives in the synced git repository under `data_apps/<slug>/`. Its questions and actions are YAML files in its collection\'s folder under `collections/data_apps/`. Its content changes in Metabase only through an import of the repository.

To check those files and rewrite them as an export does, run [mb serialization normalize](serialization.md#mb-serialization-normalize). To import the repository, run [mb git-sync import](git-sync.md#mb-git-sync-import).

## mb data-app scaffold

Scaffold a data app in the synced repository, from its root.

Run from the root of the synced git repository. Copies the Vite + React + TypeScript template into `data_apps/<slug>/`, which must be missing or empty, and writes the app\'s `data_app.yaml` and its collection\'s file under `collections/data_apps/`, with new entity IDs, and adds `.env.local`, which holds the dev preview\'s API key, to the repository\'s `.gitignore`. It doesn\'t reach Metabase: the app exists there once the repository is imported. Before `npm install`, install the SDK tag `mb data-app sdk-version` answers for the instance (`npm install @metabase/embedding-sdk-react@<tag>`): the template\'s `*` installs `latest`, which may not build the app.

```sh
mb data-app scaffold <slug> [flags]
```

| Argument | Description                              |
| -------- | ---------------------------------------- |
| `<slug>` | Data app slug (its /apps/&lt;slug> URL). |

Takes the [output](start.md#output-flags) flags.

Examples:

```sh
mb data-app scaffold sales-overview
```

## mb data-app sdk-version

Name the Embedding SDK tag that matches the instance\'s Metabase version.

Reads the instance\'s version afresh and the npm dist-tags of @metabase/embedding-sdk-react, and answers the most mature tag published for that Metabase major: its stable tag (`65-stable` for v1.65.x), or while the major has none, its beta, then its alpha tag. Exits 2 on a development build, which no published SDK matches, and on a major npm has no tag for. Text output is the bare tag, so the install composes in a shell.

JSON output carries `metabaseVersion`, `tag` and the SDK `version`.

A development build is one whose version is `vUNKNOWN`, `vLOCAL_DEV` or a `-SNAPSHOT` tag. To read the registry `npm install` uses, pass `--registry "$(npm config get registry)"`.

```sh
mb data-app sdk-version [flags]
```

| Flag                 | Description                                             |
| -------------------- | ------------------------------------------------------- |
| `--registry <value>` | npm registry URL (default: https://registry.npmjs.org). |

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Examples:

```sh
mb data-app sdk-version
mb data-app sdk-version --json
TAG=$(mb data-app sdk-version --format text) && npm install "@metabase/embedding-sdk-react@$TAG"
```

## mb data-app list

List data apps.

Admins see every app, disabled and outdated ones included, with the id of its collection; other users see only the id, slug, name and state of the apps they can open.

```sh
mb data-app list [flags]
```

Takes the [output](start.md#output-flags), [list](start.md#list-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `dataApps` (v65+, token data-apps).

Examples:

```sh
mb data-app list
mb data-app list --json
```

## mb data-app get

Get a data app by slug.

Admins get any app, disabled ones included; other users get an enabled app they can open.

```sh
mb data-app get <slug> [flags]
```

| Argument | Description                              |
| -------- | ---------------------------------------- |
| `<slug>` | Data app slug (its /apps/&lt;slug> URL). |

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `dataApps` (v65+, token data-apps).

Examples:

```sh
mb data-app get sales-overview
mb data-app get sales-overview --json --full
```

## mb data-app generate-schema

Write a data app\'s src/metabase.schema.ts, from the repository root.

Run from the root of the synced git repository. Metabase generates the Library\'s published tables, with their fields, segments and measures, and the Library\'s metrics, by numeric ID; `defineQuery` and `defineAction` definitions in `src/metabase.queries.ts` and `src/metabase.actions.ts` are written against it. The IDs are this instance\'s, so the dev preview runs against it; a production build runs the questions and actions by entity ID. Fetch it again after publishing tables or changing their metadata.

```sh
mb data-app generate-schema <slug> [flags]
```

| Argument | Description                              |
| -------- | ---------------------------------------- |
| `<slug>` | Data app slug (its /apps/&lt;slug> URL). |

Takes the [profile](start.md#profile-flags) and [connection](start.md#connection-flags) flags.

Needs `dataAppSchemaGeneration` (v65-v66, token data-apps).

Examples:

```sh
mb data-app generate-schema sales-overview
```

## mb data-app generate-queries

Write a data app\'s src/metabase.queries.ts from its question files.

Run from the root of the synced git repository. Reads the question files under `collections/data_apps/`, but for dotfiles, which an import skips, whose `collection_id` is the collection the app\'s `data_app.yaml` names: the questions the app runs. Writes the app\'s `src/metabase.queries.ts`: one `defineQuery` export per question, named after it: as it is when the name is a JavaScript identifier (`orders_by_month`), and otherwise in camel case (`Big orders` is `bigOrders`), with its entity ID and the columns it returns. With no such question, the file is written with no query. The instance resolves each question\'s query, so the tables and fields it names must exist there. A question in the folder of the app\'s collection whose `collection_id` is missing or another collection\'s is refused, with its file. So is a name that gives no export: one without an ASCII letter or digit, one that starts with a digit, a reserved word of JavaScript, such as `delete`, and `defineQuery` or `defineAction`, which the generated file imports. So are two questions whose names give the same export. Changes nothing in Metabase. Requires an admin credential.

A server with `dataAppSchemaGeneration` (v65-v66, token data-apps) generates the other way, which the command reads from the server on every run: after `npm install` in the app, it loads the `defineQuery` exports of the app\'s `src/metabase.queries.ts` with the app\'s own Vite, has Metabase build the question of each, named after its export and with its `entityId`, and replaces the question files of the app\'s collection under `collections/data_apps/` with them, leaving its action files alone. Nothing changes in Metabase until the repository is imported.

```sh
mb data-app generate-queries <slug> [flags]
```

| Argument | Description                              |
| -------- | ---------------------------------------- |
| `<slug>` | Data app slug (its /apps/&lt;slug> URL). |

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `dataApps` (v65+, token data-apps) and `queryFormConversion` (v67+).

Examples:

```sh
mb data-app generate-queries sales-overview
```

## mb data-app generate-actions

Write a data app\'s src/metabase.actions.ts from its action files.

Run from the root of the synced git repository. Reads the action files under `collections/data_apps/`, but for dotfiles, which an import skips, whose `collection_id` is the collection the app\'s `data_app.yaml` names: the actions the app runs. Writes the app\'s `src/metabase.actions.ts`: one `defineAction` export per action, named after it: as it is when the name is a JavaScript identifier (`update_order`), and otherwise in camel case (`Update order` is `updateOrder`), with its entity ID, kind and parameters. With no such action, the file is written with no action. The instance resolves each action\'s table, so the table must exist there. An action in the folder of the app\'s collection whose `collection_id` is missing or another collection\'s is refused, with its file, and so is an action of the app that isn\'t implicit. So is a name that gives no export: one without an ASCII letter or digit, one that starts with a digit, a reserved word of JavaScript, such as `delete`, and `defineQuery` or `defineAction`, which the generated file imports. So are two actions whose names give the same export. Changes nothing in Metabase. Requires an admin credential.

A server with `dataAppSchemaGeneration` (v65-v66, token data-apps) generates the other way, which the command reads from the server on every run: after `npm install` in the app, it loads the `defineAction` exports of the app\'s `src/metabase.actions.ts` with the app\'s own Vite, has Metabase build the implicit action of each, named after its export and with its `entityId`, and replaces the action files of the app\'s collection under `collections/data_apps/` with them, leaving its question files alone. Nothing changes in Metabase until the repository is imported.

```sh
mb data-app generate-actions <slug> [flags]
```

| Argument | Description                              |
| -------- | ---------------------------------------- |
| `<slug>` | Data app slug (its /apps/&lt;slug> URL). |

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `dataApps` (v65+, token data-apps) and `queryFormConversion` (v67+).

Examples:

```sh
mb data-app generate-actions sales-overview
```

## mb data-app set-enabled

Enable or disable a data app.

A new app is enabled, served to admins and the groups assigned to it; disable it to take it down. A disabled app opens only in Data Studio (Data apps → the app → Overview), and /apps/&lt;slug> says not found, admins included.

```sh
mb data-app set-enabled <slug> <enabled> [flags]
```

| Argument    | Description                                  |
| ----------- | -------------------------------------------- |
| `<slug>`    | Data app slug (its /apps/&lt;slug> URL).     |
| `<enabled>` | true to enable the app, false to disable it. |

Takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `dataApps` (v65+, token data-apps).

Examples:

```sh
mb data-app set-enabled sales-overview false
mb data-app set-enabled sales-overview true
```
