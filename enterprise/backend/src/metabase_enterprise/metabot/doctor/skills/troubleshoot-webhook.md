---
id: troubleshoot-webhook
title: Webhook calls of alerts do not arrive
description: Alerts sent to a webhook do not reach the receiving system, or the webhook test fails.
tools: [notification_channels, notification_task_history, alerts_and_subscriptions]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Metabase sends only alerts to webhooks. A dashboard subscription cannot send to a webhook: Admin > Settings > Webhooks is for alerts only, and the subscription form offers no webhook. If the admin means a dashboard subscription, tell them this, and suggest an alert on each question, or an email or Slack subscription. A subscription with a webhook channel, which only the API can add, fails before the send: in `notification_task_history`, its webhook entry in `failed-handlers` has no `channel-send` row.

Check first:
- Call `notification_channels`. It lists the webhook channels with their name, whether they are active, the host they send to and their auth method, and the webhook network policy.
- Call `notification_task_history` with status `failed` for the last days, and with the `notification_id` of the alert that the admin means and `run_type` `alert`. Look at the rows with channel type `channel/http`. If you cannot tell which one they mean, list the alerts of the failed webhook rows, and ask.
- A successful webhook send means that the receiver answered with a success status. If the receiver still shows nothing, the problem is on the receiver's side.
- If the alert has no rows, call `alerts_and_subscriptions` with its name.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Does "Send a test" on the webhook in Admin > Settings > Webhooks work? If it fails, ask them to paste the exact error that it shows. Metabase does not log the result of a test, so `read_logs` cannot give it.
2. Did anything change on the receiving system, such as its URL, its API key or its firewall?

Causes to check, most common first:

The receiver answers with an error (an HTTP status in the error of the send)
- A status from 500 up means that the receiver failed. Metabase sent the call, so the fix is on the receiver's side: ask them to check its logs.
- 401 or 403 means that the receiver refused the auth. The password, API key or token of the webhook is wrong or expired, or the auth method (`notification_channels` gives its name) is not the one that the receiver expects. The names `header`, `query-param` and `request-body` say only where Metabase puts the auth info, so ask the admin which method it is. The admin changes it in Admin > Settings > Webhooks.
- 404 means that the URL is wrong. `notification_channels` shows only the host of the URL, so ask the admin to check the full URL in Admin > Settings > Webhooks.

Metabase cannot reach the receiver (connection refused, timeout or unknown host in the error)
- Self-hosted: a firewall or proxy blocks the Metabase server from the receiver.
- "URLs referring to hosts that supply internal hosting metadata are prohibited": the webhook network policy refuses the address of the host, whatever the host is. With `external-only`, Metabase calls only public addresses. With `allow-private`, it also calls private network addresses, but not the Metabase server (localhost) or link-local addresses such as 169.254.169.254. Only `allow-all` lets it call them.

It is turned off or deleted
- `alerts_and_subscriptions` shows it. Its output says when Metabase turns off or deletes one by itself, and whom it emails about it, so ask whether someone got such an email.

The webhook channel is inactive or gone
- An error that says that the channel no longer exists or is inactive. `notification_channels` shows whether the channel is active.
- An inactive webhook was deleted in Admin > Settings > Webhooks, which no longer lists it, so it cannot be turned back on. The delete removed it from each alert and subscription, turned off each alert and archived each subscription that it left with nothing to send to, and emailed nobody. `alerts_and_subscriptions` shows such an alert turned off, with no channels. Nothing in the task history shows it, because the alert no longer runs.
- The admin adds the webhook again, sets each alert that sent to the old one to send to the new one, and turns each alert that the delete turned off back on: a new channel does not turn it on. Only the API sets a webhook on a subscription, and restores a subscription that the delete archived.

Trap: Metabase calls the webhook from the Metabase server, not from the admin's computer. A call that works from their laptop does not prove that Metabase can reach the receiver.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/configuring-metabase/webhooks.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/notifications.html
- https://www.metabase.com/docs/latest/questions/alerts.html
