---
id: troubleshoot-slack
title: Slack messages of alerts and subscriptions do not arrive
description: Dashboard subscriptions or alerts stopped arriving in Slack, or never arrive in one Slack channel.
tools: [notification_channels, notification_task_history, alerts_and_subscriptions]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- Call `notification_channels`. If it says that no Slack app token is set, that is the cause: Metabase sends no Slack message. An alert with a chart or a table for Slack fails with the error `Slack is not connected: no Slack app token is set`. A dashboard subscription, or an alert of text only, shows success although nothing went out.
- If it says that Slack refused the token, that is the most likely cause. A failed Slack send with the error type `slack/invalid-token` confirms it.
- Call `notification_task_history` with status `failed` for the last days, and with the `notification_id` of the alert or subscription that the admin means and `run_type` `alert` or `subscription`. Look at the rows with channel type `channel/slack`. If you cannot tell which one they mean, list the alerts and subscriptions of the failed Slack rows, and ask.
- If the alert or subscription has no rows, or when you need its Slack channel, call `alerts_and_subscriptions` with its name.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Do all Slack messages stop, or only those to one Slack channel?
2. Did anything change in Slack, such as a removed or reinstalled Metabase app, or a renamed, archived or private channel?

Causes to check, most common first:

The token is revoked or invalid (error type `slack/invalid-token`, or "Slack refused the token: yes")
- Someone removed the Metabase app from the Slack workspace, or its token was revoked or rotated. Metabase does not retry these sends. The admin reconnects Slack in Admin > Settings > Slack with a new Bot User OAuth Token.

The Slack channel is not found (error type `slack/channel-not-found`)
- The channel was archived or deleted, or it is private and the Metabase app is not a member. The admin invites the app to the private channel, or changes the channel of the alert or subscription.
- A rename breaks only a Slack channel that `alerts_and_subscriptions` shows with no channel id: the send uses the channel id when it is set, and the saved name otherwise.

It is turned off, archived or deleted
- `alerts_and_subscriptions` shows it. Its output says when Metabase turns off, archives or deletes one by itself, and whom it emails about it, so ask whether someone got such an email.

No Slack app token
- `notification_channels` says that no Slack app token is set. The admin connects Slack in Admin > Settings > Slack.

Other Slack errors
- Quote the error of the failed send from `notification_task_history` to the admin. Slack's error code is after "Slack API error:".

Docs pages for this problem:
- https://www.metabase.com/docs/latest/configuring-metabase/slack.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/notifications.html
- https://www.metabase.com/docs/latest/dashboards/subscriptions.html
- https://www.metabase.com/docs/latest/questions/alerts.html
