---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb subscription"
summary: "Manage subscriptions (scheduled dashboard delivery)."
---

# mb subscription

Manage subscriptions (scheduled dashboard delivery).

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get notification`: channel schedules, recipients, skip_if_empty, per-subscription filter values
- `mb skills get dashboard`: the dashboard and dashcards a subscription delivers

A subscription delivers one dashboard on a schedule. To watch one card and send when a condition holds, use `mb alert`. The two have different schedules, channels and recipients, so never reuse one\'s body for the other.

## mb subscription list

List dashboard subscriptions.

`--full` adds each card\'s `download_perms`, which `mb subscription get` doesn\'t carry.

```sh
mb subscription list [flags]
```

| Flag                     | Description                                                                                         |
| ------------------------ | --------------------------------------------------------------------------------------------------- |
| `--dashboard-id <value>` | Only subscriptions on this dashboard ID, as `mb dashboard subscriptions <dashboard-id>` lists them. |
| `--archived`             | Show archived subscriptions instead of active ones.                                                 |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb subscription list
mb subscription list --dashboard-id 10 --json
mb subscription list --archived --json
```

## mb subscription get

Get a dashboard subscription by id.

The compact view holds `id`, `name`, `dashboard_id`, `collection_id`, `archived`, `skip_if_empty`, the pinned `cards`, and the `channels` with their schedules and recipients. `--full` adds the rest, such as the hydrated `creator` and the entity ids.

```sh
mb subscription get <id> [flags]
```

| Argument | Description      |
| -------- | ---------------- |
| `<id>`   | Subscription id. |

Examples:

```sh
mb subscription get 1
mb subscription get 1 --full --json
```

## mb subscription create

Create a dashboard subscription from JSON.

The JSON body needs `name`, `dashboard_id`, `cards`, and `channels`. Each card is `{id, dashboard_card_id, include_csv, include_xls}` — get both ids from `mb dashboard cards <dashboard-id>`. Each channel is `{channel_type: email|slack|http, schedule_type: hourly|daily|weekly|monthly}` plus the fields its schedule needs: `daily` needs `schedule_hour` (0-23); `weekly` also needs `schedule_day` (mon..sun); `monthly` also needs `schedule_frame` (first|mid|last). Email recipients are `[{email: "a@b.com"} | {id: <user-id>}]`; Slack targets a channel via `details: {channel: "#general"}`. Non-empty `parameters` (filter values for this subscription only) need `dashboardSubscriptionFilters` (token dashboard_subscription_filters) and are refused (exit 2) without it, since such a server would send the dashboard\'s own filter values instead. Without a configured channel, the server accepts the body and never delivers anything. Check first: `mb setting get 'email-configured?'` for email, `mb setting get 'slack-token-valid?'` for Slack. Quote the key, since `?` is a shell glob. Reading these takes an admin: if the server refuses, ask the user whether the channel is set up.

A channel is `enabled` unless it says otherwise.

```sh
mb subscription create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb subscription create --body '{"name":"Daily orders","dashboard_id":10,"cards":[{"id":94,"dashboard_card_id":87,"include_csv":false,"include_xls":false}],"channels":[{"channel_type":"email","schedule_type":"daily","schedule_hour":8,"recipients":[{"email":"team@example.com"}]}]}'
cat subscription.json | mb subscription create
mb subscription create --file subscription.json
```

## mb subscription update

Update a dashboard subscription by id.

Patches only the fields you send: `name`, `cards`, `channels`, `skip_if_empty`, `parameters`, `archived`. `cards` and `channels` replace the whole list, so send every card and channel you want to keep — `mb subscription get <id> --full` prints the current ones. A subscription\'s `dashboard_id` and `collection_id` are fixed at creation and cannot be changed. Non-empty `parameters` need `dashboardSubscriptionFilters` (token dashboard_subscription_filters) and are refused (exit 2) without it, as on `mb subscription create`.

`archived` and `skip_if_empty` keep their current values when the patch leaves them out.

```sh
mb subscription update <id> [flags]
```

| Argument | Description      |
| -------- | ---------------- |
| `<id>`   | Subscription id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb subscription update 1 --body '{"name":"Daily orders"}'
mb subscription update 1 --body '{"channels":[{"channel_type":"email","schedule_type":"weekly","schedule_hour":8,"schedule_day":"mon","recipients":[{"email":"team@example.com"}]}]}'
mb subscription update 1 --file patch.json
```

## mb subscription archive

Archive a dashboard subscription by id, stopping all deliveries.

Archiving also disables every channel on the subscription. Restore it with `mb subscription update <id> --body '{"archived":false}'`, then re-enable its channels.

Metabase can\'t delete a subscription, so archiving is as far as removal goes.

```sh
mb subscription archive <id> [flags]
```

| Argument | Description      |
| -------- | ---------------- |
| `<id>`   | Subscription id. |

Examples:

```sh
mb subscription archive 1
mb subscription archive 1 --json
```
