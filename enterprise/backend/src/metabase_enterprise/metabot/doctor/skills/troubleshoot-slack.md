---
id: troubleshoot-slack
title: Slack messages of alerts and subscriptions do not arrive
description: Dashboard subscriptions or alerts stopped arriving in Slack, or never arrive in one Slack channel.
tools: [notification_channels, notification_sends, alerts_and_subscriptions]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- Call `notification_channels`. If it says that no Slack app token is set, that is the cause: Metabase sends no Slack message, and no Slack failure shows in `notification_sends`.
- If it says that Slack refused the token, that is the most likely cause. A failed Slack send with the error type `slack/invalid-token` confirms it.
- Call `notification_sends`. Look at the `Slack` lines of the alert or subscription that the admin means, and at failed Slack sends of the others. If you cannot tell which one they mean, list the ones it shows with Slack, and ask.
- If the alert or subscription is not in `notification_sends`, or when you need its Slack channel, call `alerts_and_subscriptions` with its name.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Do all Slack messages stop, or only those to one Slack channel?
2. Did anything change in Slack, such as a removed or reinstalled Metabase app, or a renamed, archived or private channel?

Causes to check, most common first:

The token is revoked or invalid (error type `slack/invalid-token`, or "Slack refused the token: yes")
- Someone removed the Metabase app from the Slack workspace, or its token was revoked or rotated. Metabase does not retry these sends. The admin reconnects Slack in Admin > Settings > Slack with a new Bot User OAuth Token.

The Slack channel is not found (error type `slack/channel-not-found`)
- The channel was renamed, archived or deleted, or it is private and the Metabase app is not a member. The admin invites the app to the private channel, or changes the channel of the alert or subscription.

It is turned off, archived or deleted
- `alerts_and_subscriptions` shows it. Its output says when Metabase turns off, archives or deletes one by itself, and whom it emails about it, so ask whether someone got such an email.

No Slack app token
- `notification_channels` says that no Slack app token is set. The admin connects Slack in Admin > Settings > Slack.

Other Slack errors
- Quote the error of the failed send from `notification_sends` to the admin. Slack's error code is after "Slack API error:".

Docs pages for this problem:
- configuring-metabase/slack.md
- troubleshooting-guide/notifications.md
- dashboards/subscriptions.md
- questions/alerts.md
