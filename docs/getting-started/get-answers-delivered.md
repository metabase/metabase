---
title: "Get answers delivered to you"
summary: "Subscribe to dashboards, set up alerts on questions, and export results."
---

# Get answers delivered to you

> Prefer to learn with an AI agent? Check out the [Learn Metabase Claude skill](https://www.metabase.com/learn/cheat-sheets/claude-skill-learn-metabase).

You can export data from a Metabase dashboard or question, and Metabase can also send you the results on a schedule or when something changes.

There are three ways to get data from a Metabase dashboard or question:

- **Dashboard subscriptions** send a whole dashboard on a schedule, like a weekly sales report every Monday morning
- **Alerts** watch a single question and tell you when its results return something, or when a number crosses a goal
- **Exports** give you the data immediately, as a spreadsheet, image, or PDF

## Subscribe to a dashboard to get it on a schedule

A dashboard subscription sends a snapshot of the dashboard's cards by email or Slack. You can subscribe yourself, your teammates, a Slack channel, and even people who don't have a Metabase account.

1. Open the dashboard and click the **Subscriptions** icon in the top right (it looks like an envelope with a plus sign).
2. Choose **Email it** or **Send it to Slack**.
3. Add recipients. For email, type a person's name or any email address. For Slack, pick a channel or a person's Slack username.
4. Pick how often to send it (hourly, daily, weekly, or monthly) and at what time.
5. Click **Done**.

To see what the message will look like, click **Send email now** (or **Send to Slack now**). We recommend sending the first test to yourself before adding others, or a team.

A few options worth knowing about:

- **Don't send if there aren't results.** Turn this on for dashboards that act like alerts, for example "Outages this week." People will only get a message when there's something to see and act on.
- **Attach results.** For email subscriptions, you can attach the data behind any card as a CSV or Excel file.
- **Attach a PDF of the dashboard.** Include the whole dashboard as a PDF, in addition to the image.

The subscription uses the dashboard's default filter values. If you changed filters while exploring, those changes don't carry over into the subscription.

See [Dashboard subscriptions](../dashboards/subscriptions.md) for all the details.

## Set up an alert to be notified of changes

Alerts work on individual questions, not dashboards. Instead of sending a report on a schedule no matter what, an alert checks the question on a schedule and only tells you when something worth knowing has happened.

There are three kinds of alerts:

- **When the question returns any results.** Works for any question. This is useful for questions that are usually empty. For example, a question that lists reviews with fewer than three stars from the past day will only return results when a customer is unhappy.
- **When a time series crosses a goal line.** For line, bar, and area charts with a goal line set, like daily signups dropping below a target.
- **When a progress bar reaches or drops below its goal.** For progress bar charts, like quarterly sales reaching the quarter's target.

To create an alert:

1. Open a saved question. (If you're working on a new question, save it first.)
2. Click the **...** menu in the top right and select **Create an alert**.
3. Choose what you want to be alerted about.
4. Choose how often Metabase should check the question.
5. Choose where to send the alert: email, Slack, or a webhook.
6. Click **Done**.

To check that it works, click **Send now** before you click **Done**. Metabase only sends an alert if the question returns results, so a test of an empty question won't send anything.

If you only care about something happening once, like hitting a milestone, turn on **Delete this Alert after it's triggered** under **More options**.

Email alerts include the question's results as a CSV file, so you can open the data in a spreadsheet straight from your inbox.

See [Alerts](../questions/alerts.md) for more.

## Choose where your answers go: email, Slack, or webhooks

Subscriptions and alerts can go to a few different places, depending on what your admin has set up:

- **Email** works for anyone with an email address, inside or outside your company (unless your admin limits which domains can receive them).
- **Slack** sends to a channel or to a person directly (sending to a private channel takes some extra setup from an admin).
- **Webhooks** send alerts to other tools, like an incident management system or your own app (only available to admins).

If you don't see the **Subscriptions** icon on a dashboard or the **Create an alert** option on a question, your admin may not have set up email or Slack yet, or you may not have permission to create them.

## Export results when you need a file right now

Sometimes you just need the data in a spreadsheet, or a chart for a slide. Exports give you a file on the spot.

**From a question**, click the **Download** icon at the bottom right and pick a format:

- **.csv** or **.xlsx** to keep working with the data in a spreadsheet.
- **.json** for feeding the data into another program.
- **.png** to get the chart as an image.

You can choose to download **formatted** results, which look the way they do in Metabase (currency symbols, rounded numbers, etc.), or raw values.

**From a dashboard card**, hover over the card, click its **...** menu, and select **Download results**. You get the same format choices as for a question.

If you don't see the download options, you may not have permission to download results. Ask your admin.

See [Exporting results](../questions/exporting-results.md) for row limits and other details.

## Further reading

- [Dashboard subscriptions](../dashboards/subscriptions.md)
- [Alerts](../questions/alerts.md)
- [Exporting results](../questions/exporting-results.md)
- [Explore dashboards](./explore-dashboards.md)
- [Ask a business question](./ask-business-question.md)
