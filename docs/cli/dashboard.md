---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb dashboard"
summary: "Manage dashboards."
---

# mb dashboard

Manage dashboards.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get dashboard`: 24-column grid layout, filters, cross-filtering, click behavior, tabs
- `mb skills get visualization`: dashcard display and visualization_settings

A parameter\'s `id` is any non-blank string unique within the dashboard, and each dashcard\'s `parameter_mappings[].parameter_id` must match one exactly.

## Dashcards

A dashboard groups cards (questions, models, metrics) into one layout. Each card on a dashboard is a dashcard: a placement with its own `id`, a position (`row`, `col`) and a size (`size_x`, `size_y`). Dashcards live in the dashboard\'s `dashcards` array.

## Dashboard parameters (filters)

A dashboard\'s `parameters` are its filter widgets, such as `string/=`, `string/contains`, `number/between`, `date/range`, `category`, `id` or `temporal-unit`. To read them, run `mb dashboard get <id> --fields parameters --json`. To change them, change that array and send all of it back with `mb dashboard update <id> --body '{"parameters":[…]}'`.

A parameter\'s `id` needn\'t be random: its `slug` (`order_status`) is a good choice, and [mb uuid](uuid.md) makes an opaque one if you want it.

## mb dashboard list

List dashboards.

Leaves out each dashboard\'s dashcards and tabs, which `mb dashboard get <id>` returns. `--filter archived` lists archived dashboards instead of active ones.

```sh
mb dashboard list [flags]
```

| Flag               | Description                                         |
| ------------------ | --------------------------------------------------- |
| `--filter <value>` | Filter preset: all\|mine\|archived. Default: `all`. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb dashboard list
mb dashboard list --json
mb dashboard list --filter archived --json
```

## mb dashboard get

Get a dashboard by id.

The compact view leaves out the filters (`parameters`) and each dashcard\'s `series` and settings, so never send it back through `mb dashboard update`. Read the filters with `--fields parameters`.

The compact view carries `id`, `name`, `description`, `archived`, `collection_id`, and the `dashcards` and `tabs` in compact form (each dashcard\'s `id`, `card_id`, tab, position, size and `parameter_mappings`). `--full` returns the whole hydrated dashboard, each dashcard with its card.

```sh
mb dashboard get <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Dashboard id. |

Examples:

```sh
mb dashboard get 1
mb dashboard get 1 --json
mb dashboard get 1 --json --full
```

## mb dashboard cards

List dashcards on a dashboard.

```sh
mb dashboard cards <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Dashboard id. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb dashboard cards 1
mb dashboard cards 1 --json
```

## mb dashboard parameter-values

Fetch the selectable values for a dashboard parameter.

Returns `{ values, has_more_values }`. With \--query the server returns only values containing the substring (first 1000 matches, in any case). \--constraints sets other parameters\' values, by parameter id, which narrow the values of a parameter linked to them; an array sets several values.

The values come from the parameter\'s static list, its source card, or the field it\'s mapped to.

```sh
mb dashboard parameter-values <dashboard-id> <parameter-id> [flags]
```

| Argument or flag        | Description                                                                                                               |
| ----------------------- | ------------------------------------------------------------------------------------------------------------------------- |
| `<dashboard-id>`        | Dashboard id.                                                                                                             |
| `<parameter-id>`        | Parameter id (the parameter\'s id, not its slug).                                                                         |
| `--query <value>`       | Substring to search values for (server-side).                                                                             |
| `--constraints <value>` | JSON object of other parameters\' values by parameter id, narrowing a linked parameter (e.g. \'{\"a1b2c3\":\"Gizmo\"}\'). |

Examples:

```sh
mb dashboard parameter-values 1 order_status --json
mb dashboard parameter-values 1 order_status --query Cam --json
mb dashboard parameter-values 1 product_name --constraints '{"category":["Gizmo","Widget"]}' --json
```

## mb dashboard subscriptions

List subscriptions on a dashboard.

Manage them with `mb subscription get|update|archive`, which take the subscription id printed here. `mb subscription create` adds a subscription, and takes no id.

```sh
mb dashboard subscriptions <id> [flags]
```

| Argument or flag | Description                                         |
| ---------------- | --------------------------------------------------- |
| `<id>`           | Dashboard id.                                       |
| `--archived`     | Show archived subscriptions instead of active ones. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb dashboard subscriptions 10
mb dashboard subscriptions 10 --json
```

## mb dashboard create

Create a dashboard from JSON.

Every dashcard must include card_id (a card id, or null for a virtual card). Any positive card_id is pre-flight-validated (exists and readable, not archived) before the dashboard is created. When a card fails that check, nothing is written: stdout gets `{ "ok": false, "errors": [{ "path", "message" }] }`, one entry per such dashcard with a `path` like `/dashcards/3/card_id`, and the command exits 2. No flag skips the check. A virtual card (text, heading, link, …) also needs `visualization_settings.virtual_card`, such as `{"display": "heading"}`. A negative dashcard or tab id creates a new one. Send `tabs` together with `dashcards`: the server doesn\'t read `tabs` without `dashcards`. The grid is 24 columns wide, so keep `col` + `size_x` at 24 or less, and the server stores overlaps as sent. A parameter filters a card only through that dashcard\'s `parameter_mappings`. An unknown parameter `type` is refused before sending, and the error lists every allowed type. The body takes the same `dashcards`, `tabs` and `parameters` as `mb dashboard update`, so one call can lay out the whole dashboard.

With dashcards in the body, a follow-up update applies them and the tabs, and the command prints the dashboard as that update left it; when that update fails, the dashboard still exists.

If the follow-up update fails, the error reads `dashboard <id> created but the follow-up update to dashboard <id> failed: <reason>; dashcards not applied`. Send the layout again with `mb dashboard update <id> --body '{"dashcards":[…]}'`, or archive the dashboard with [`mb dashboard archive`](#mb-dashboard-archive).

```sh
mb dashboard create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat dashboard.json | mb dashboard create
mb dashboard create --file dashboard.json
mb dashboard create --body '{"name":"My Dashboard","collection_id":4}'
mb dashboard create --body '{"name":"D","dashcards":[{"id":-1,"card_id":42,"row":0,"col":0,"size_x":12,"size_y":6}]}'
```

## mb dashboard update

Update a dashboard (and optionally its dashcards/tabs) by id.

dashcards, tabs and parameters each replace the whole list, and an entry the list leaves out is deleted. To change one dashcard, use `mb dashboard update-dashcard`. To change a list, read it with `mb dashboard get <id> --json --fields parameters,dashcards,tabs --max-bytes 0`, edit it and send all of it. Never send back the output of a plain `get --json`: it leaves out `parameters` and each dashcard\'s `series` and settings, so the filters and overlaid series would be lost. The `dashboard` skill shows how to trim what you read.

A body with dashcards and no tabs keeps the current tabs, and on a dashboard with several tabs every dashcard then needs its dashboard_tab_id. Send tabs to change them, or [] with every dashboard_tab_id null to remove them all.

Every dashcard must include card_id (a card id, or null for a virtual card). Any positive card_id is pre-flight-validated (exists and readable, not archived) before the PUT. When a card fails that check, nothing is written: stdout gets `{ "ok": false, "errors": [{ "path", "message" }] }`, one entry per such dashcard with a `path` like `/dashcards/3/card_id`, and the command exits 2. No flag skips the check.

A virtual card (text, heading, link, …) also needs `visualization_settings.virtual_card`, such as `{"display": "heading"}`. A negative dashcard or tab id creates a new one. Send `tabs` together with `dashcards`: the server doesn\'t read `tabs` without `dashcards`. The grid is 24 columns wide, so keep `col` + `size_x` at 24 or less, and the server stores overlaps as sent. A parameter filters a card only through that dashcard\'s `parameter_mappings`. An unknown parameter `type` is refused before sending, and the error lists every allowed type.

```sh
mb dashboard update <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Dashboard id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb dashboard update 1
mb dashboard update 1 --file patch.json
mb dashboard update 1 --body '{"name":"renamed"}'
mb dashboard update 1 --body '{"dashcards":[{"id":-1,"card_id":42,"row":0,"col":0,"size_x":12,"size_y":6}]}'
```

## mb dashboard update-dashcard

Patch a single dashcard\'s layout or settings on a dashboard.

Merges the patch into one dashcard and writes the dashboard\'s dashcards back, with the other dashcards and the tabs unchanged. The patch takes `row`, `col`, `size_x`, `size_y`, `dashboard_tab_id`, `parameter_mappings`, `inline_parameters`, `visualization_settings` and `series`; an empty patch or any other key is refused before sending. Prints the updated dashcard.

```sh
mb dashboard update-dashcard <dashboard-id> <dashcard-id> [flags]
```

| Argument         | Description   |
| ---------------- | ------------- |
| `<dashboard-id>` | Dashboard id. |
| `<dashcard-id>`  | Dashcard id.  |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb dashboard update-dashcard 1 5 --body '{"row":2,"col":0}'
mb dashboard update-dashcard 1 5 --body '{"size_x":12,"size_y":4}'
cat patch.json | mb dashboard update-dashcard 1 5
```

## mb dashboard copy

Copy a dashboard, with its tabs and dashcards, into a collection.

The copy references the source cards; \--deep duplicates its questions and metrics into the target collection instead and keeps referencing its models. A dashboard holding dashboard questions must be copied with \--deep. Copied into the source dashboard\'s own collection, a duplicated card\'s name gets the suffix \" - Duplicate\", translated into your Metabase language. Without \--collection-id the copy lands in the root collection. Archived cards, cards you cannot read, and every card on a dashcard whose main card you cannot read are left out and listed by id as `uncopied`, once per dashcard they sat on. A left-out main card takes its dashcard with it; a left-out series card stays on a dashcard whose main card is referenced and is dropped from one whose main card is duplicated. Action, link and placeholder dashcards are not copied.

```sh
mb dashboard copy <id> [flags]
```

| Argument or flag                | Description                                                      |
| ------------------------------- | ---------------------------------------------------------------- |
| `<id>`                          | Dashboard id.                                                    |
| `--name <value>`                | Name for the copy (default: the source name).                    |
| `--collection-id <value>`       | Collection to copy into (default: root).                         |
| `--collection-position <value>` | Pin the copy at this position in the collection.                 |
| `--description <value>`         | Description for the copy (default: the source description).      |
| `--deep`                        | Duplicate the questions and metrics instead of referencing them. |

Examples:

```sh
mb dashboard copy 1
mb dashboard copy 1 --deep --collection-id 4 --name "Orders (copy)" --json
```

## mb dashboard verify

Mark a dashboard verified, or withdraw the mark with \--remove.

Records a moderation review on the dashboard (admins only). Verify only what you checked and the user approved. Verified content carries a check mark in the product and ranks higher in search. Each call adds a review and makes it the dashboard\'s most recent one; `--remove` records a review with no status, which withdraws the verification. `--text` stores a note with the review. `dashboard get <id> --fields moderation_reviews` reads the reviews, newest first. Prints the review.

The `status` of the first review (`verified` or `null`) is the current state.

To find only verified content, run `mb search --verified`.

```sh
mb dashboard verify <id> [flags]
```

| Argument or flag | Description                                       |
| ---------------- | ------------------------------------------------- |
| `<id>`           | Dashboard id.                                     |
| `--text <value>` | Note stored with the review.                      |
| `--remove`       | Withdraw the verification instead of granting it. |

Needs `contentVerification` (token content_verification).

Examples:

```sh
mb dashboard verify 1
mb dashboard verify 1 --text "Reviewed the joins" --json
mb dashboard verify 1 --remove
```

## mb dashboard archive

Archive (soft-delete) a dashboard by id.

Sets `archived: true`. The dashboard stays readable through `dashboard list --filter archived` and `dashboard get <id>`; `mb dashboard update <id> --body '{"archived":false}'` restores it.

```sh
mb dashboard archive <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Dashboard id. |

Examples:

```sh
mb dashboard archive 1
mb dashboard archive 1 --json
```
