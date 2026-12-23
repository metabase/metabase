---
id: troubleshoot-email
title: Emails of alerts and subscriptions do not arrive
description: The test email fails, emails never arrive, or dashboard subscriptions or alerts stopped arriving by email, for everyone or for some recipients.
tools: [notification_channels, notification_task_history, alerts_and_subscriptions]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- Call `notification_channels`. If it says that no SMTP host is set, that is the cause: Metabase sends no email, but its task history still shows each email send as a success. Tell the admin, and stop looking for other causes of the email problem. When other channels, such as Slack or a webhook, fail too, look for their causes as well.
- Call `read_logs` with the namespace `metabase.channel.email` and level `warn`. When the SMTP settings were saved and the connection failed, it has "Problem connecting to mail server" with the reason.
- Call `notification_task_history` with status `failed` for the last days, and with the `notification_id` of the alert or subscription that the admin means and `run_type` `alert` or `subscription`. Look at the rows with channel type `channel/email`. If you cannot tell which one they mean, list the alerts and subscriptions of the failed email rows, and ask.
- A successful email send only means that the SMTP server accepted the email. It does not show that it reached the inbox. When the send succeeded and email is set up, what happened next is in the logs of the mail server, so ask the admin to check them for that email.
- If the alert or subscription has no rows, or when you need its recipients, call `alerts_and_subscriptions` with its name. An alert that sends only when its question has results, or a subscription that skips empty results, sends nothing when there are none: its notification-send row shows success, and its run has no channel-send row. When the email channel-send succeeded, an empty result is not the cause.
- Do not ask whether this is Metabase Cloud or self-hosted: `instance_status` gives the hosting.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Does the "Send test email" button in Admin > Settings > Email work? If it fails, ask them to paste the exact error that it shows. The server logs do not have the reason of a failed test email, so `read_logs` cannot give it.
2. Is every email affected, or only one subscription or alert, or only some recipients?

Causes to check, most common first:

No SMTP host
- `notification_channels` says that no SMTP host is set. The admin sets up email in Admin > Settings > Email.

Test email fails, or email sends fail
- The SMTP host, port, security or credentials are wrong. `notification_channels` gives the host, port and security: look for a typo in the host, and ask the admin to compare them with the settings that their mail provider gives. When SMTP settings are saved and the connection fails, the server logs have "Problem connecting to mail server" with the reason, and up to four "Error testing SMTP connection" lines, because Metabase tries each security option. The first of those lines is for the settings that they entered. `read_logs` with the namespace `metabase.channel.email` gives these lines.
- Self-hosted: a firewall blocks outgoing mail from the Metabase server to the SMTP port.
- The SMTP server refuses the sender address or limits how many emails it accepts. The error of the failed send in `notification_task_history` says so.

Test email works, but emails don't arrive
- The SMTP server accepts the email, but it is filtered as spam or rejected later. Ask them to check the spam folder and the logs of the mail server.

Emails of many alerts and subscriptions are late or missing
- Metabase sends alerts and subscriptions with a few workers: the setting `notification-thread-pool-size`, 3 by default, which the environment variable MB_NOTIFICATION_THREAD_POOL_SIZE sets. A send runs the queries of its questions first, so slow queries can keep each worker busy while the other sends wait. Call `notification_task_history` with status `started`: notification-send rows that started long ago and did not end are the sends that keep the workers busy. A send that waits has no notification-send row yet, so it does not show there. While a send of an alert or a subscription waits, its next send replaces it, so the two go out once. The admin makes the slow questions faster, or sets a larger pool size.

It is turned off, archived or deleted
- `alerts_and_subscriptions` shows it. Its output says when Metabase turns off, archives or deletes one by itself, and whom it emails about it, so ask whether someone got such an email.

Only one alert or subscription, or only some recipients
- Its sends fail. `notification_task_history` with its `notification_id` and `run_type` gives the error of each failed send.
- The send fails with "Invalid Addresses" or a 550 reply for some recipients: the SMTP server that Metabase sends to refused them during the send, so the email never left it and the recipient's own mail server never got it. This error alone does not show that the recipient's mailbox does not exist: only the text of the reply says why the server refused, so give it to the admin. A server that only sends to the company's own domains refuses outside addresses this way. The admin checks the server's rules for that recipient's domain.
- The recipient is not on the list of the alert or subscription, their address has a typo, or their user account is deactivated. `alerts_and_subscriptions` lists the email addresses of each channel, and the deactivated users of an alert.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/cant-send-email.html
- https://www.metabase.com/docs/latest/configuring-metabase/email.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/notifications.html
- https://www.metabase.com/docs/latest/dashboards/subscriptions.html
- https://www.metabase.com/docs/latest/questions/alerts.html
