---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb alert"
summary: "Manage alerts (scheduled card delivery on a condition)."
---

# mb alert

Manage alerts (scheduled card delivery on a condition).

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get notification`: send conditions, cron schedules, handlers and recipients, testing a send

An alert watches one card and fires when its send condition holds. To deliver a dashboard on a schedule, use `mb subscription`. The two have different schedules, channels and recipients, so never reuse one\'s body for the other.

Metabase keeps its internal system-event notifications in the same API as question alerts, with ids alongside theirs. Sending one would fire an internal Metabase email, which is why the commands that take an alert id accept a card alert\'s only.

## mb alert list

List question alerts.

Archived (inactive) alerts are hidden unless you pass \--include-inactive. System-event notifications, which share the same API, are never listed here.

```sh
mb alert list [flags]
```

| Flag                     | Description                                                                  |
| ------------------------ | ---------------------------------------------------------------------------- |
| `--card-id <value>`      | Only alerts watching this card ID, as `mb card alerts <card-id>` lists them. |
| `--creator-id <value>`   | Only alerts created by this user id.                                         |
| `--recipient-id <value>` | Only alerts delivered to this user id.                                       |
| `--include-inactive`     | Include archived (inactive) alerts.                                          |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb alert list
mb alert list --card-id 94 --json
mb alert list --include-inactive --json
```

## mb alert get

Get a question alert by id.

`--full` includes the hydrated card the alert watches, alongside its schedules and handlers. An id that names anything other than a card alert is refused (exit 2).

The compact view holds `id`, `payload_type`, `active`, `creator_id`, the `payload` (`card_id`, `send_condition`, `send_once`), the cron `subscriptions`, and the `handlers` with their recipients.

```sh
mb alert get <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Alert id.   |

Examples:

```sh
mb alert get 9
mb alert get 9 --full --json
```

## mb alert create

Create a question alert from JSON.

The JSON body needs `payload`, `subscriptions`, and `handlers`. `payload` is `{card_id, send_condition, send_once}` — `send_condition` is has_result (the card returns any row), goal_above, or goal_below (both need a goal set on the card\'s visualization). `subscriptions` is a list of `{cron_schedule}` in Quartz 7-field form (`0 0 8 * * ? *` = daily at 08:00 in the instance\'s report timezone). `handlers` is a list of `{channel_type: channel/email|channel/slack|channel/http, recipients}`; each recipient is `{type: "notification-recipient/user", user_id}` or `{type: "notification-recipient/raw-value", details: {value: "a@b.com"}}`. Without a configured channel, the server accepts the body and never delivers anything. Check first: `mb setting get 'email-configured?'` for email, `mb setting get 'slack-token-valid?'` for Slack. Quote the key, since `?` is a shell glob. Reading these takes an admin: if the server refuses, ask the user whether the channel is set up.

```sh
mb alert create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb alert create --body '{"payload":{"card_id":94,"send_condition":"has_result"},"subscriptions":[{"cron_schedule":"0 0 8 * * ? *"}],"handlers":[{"channel_type":"channel/email","recipients":[{"type":"notification-recipient/raw-value","details":{"value":"team@example.com"}}]}]}'
cat alert.json | mb alert create
mb alert create --file alert.json
```

## mb alert update

Update a question alert by id.

Patches only the top-level fields you send: `payload`, `subscriptions`, `handlers`, `active`. Fields inside `payload` merge over the current ones, so `{"payload":{"send_condition":"goal_above"}}` keeps the card. `subscriptions` and `handlers` replace the whole list, so send every schedule and recipient you want to keep — `mb alert get <id>` prints the current ones. An alert\'s card cannot be moved to a different card. An id that names anything other than a card alert is refused (exit 2).

Don\'t send a `payload.id`: it passes on, and on some patch releases one that differs from the stored id makes the server delete the payload and insert a new one.

```sh
mb alert update <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Alert id.   |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb alert update 9 --body '{"payload":{"send_condition":"goal_above"}}'
mb alert update 9 --body '{"subscriptions":[{"cron_schedule":"0 0 9 * * ? *"}]}'
mb alert update 9 --body '{"active":true}'
```

## mb alert send

Send a question alert now, off-schedule.

Delivers to every handler on the alert, ignoring its schedule. The server still skips the delivery when the alert\'s card is archived or its send condition does not hold (no rows for has_result, goal not met); status reports sent or skipped with the server\'s skip_reason, in the server\'s language, or null where the server does not say. Requires the channel to be configured on the server (email needs SMTP set up). An id that names anything other than a card alert is refused (exit 2).

```sh
mb alert send <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Alert id.   |

Examples:

```sh
mb alert send 9
mb alert send 9 --json
```

## mb alert archive

Archive a question alert by id, stopping all deliveries.

Deactivates the alert and drops its scheduled trigger. `mb alert list --include-inactive` still shows it, and `mb alert update <id> --body '{"active":true}'` brings it back. An id that names anything other than a card alert is refused (exit 2).

```sh
mb alert archive <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Alert id.   |

Examples:

```sh
mb alert archive 9
mb alert archive 9 --json
```
