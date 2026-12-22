---
title: Dashboard subscriptions
summary: Email or Slack a dashboard's results on a schedule, even to people without a Metabase account.
redirect_from:
  - /docs/latest/users-guide/dashboard-subscriptions
  - /docs/latest/enterprise-guide/dashboards-subscriptions
---

# Dashboard subscriptions

Dashboard subscriptions allow you to send the results of questions on a dashboard to people via email or Slack - even to people who lack an account in your Metabase.

If your Metabase has email or Slack set up, all you need to do is create a dashboard, add subscribers to it, and tell Metabase how often you'd like to send out an update. You can set up as many subscriptions to a dashboard as you like, and if you make any changes to the dashboard, Metabase will update the subscriptions the next time they're delivered.

## Enabling dashboard subscriptions

To enable dashboard subscriptions, your administrators will need to have set up email or Slack for your Metabase. See [Setting up email](../configuring-metabase/email.md) or [Setting up Slack](../configuring-metabase/slack.md).

## Set up a dashboard subscription

To set up a subscription to a dashboard,

1. Click on the **three dots** icon. Select **Subscriptions**.

   ![Select subscriptions from menu](https://cdn.metabase.com/docs/d37a28d716ff08eb1068dd0583af9f6defed7d629ae5fdae01a90a5d1c6f68d1/select-subscriptions.png?w=2282&h=790)

2. Metabase will slide out a sidebar on the right, with an option to set up a subscription via email or Slack.

3. Configure [subscription recipients](#subscription-recipients) and [frequency](#frequency-and-timing). Optionally, you can configure filter and attachment settings.

   ![Dashboard subscription email options](https://cdn.metabase.com/docs/7c5ef1e031dea5afbfca7d885e75c7176cb803095551dfc2247a04e0dd66aa30/email-options.png?w=2922&h=1916)

### Subscription recipients

#### Email

You can send email subscriptions both to people who have Metabase accounts (by typing their names) and to people outside Metabase (by typing their email).

On Metabase [Pro](https://www.metabase.com/product/pro) and [Enterprise](https://www.metabase.com/product/enterprise), admins can limit email recipients to [approved domains for notifications](../configuring-metabase/email.md#approved-domains-for-notifications) and [configure which recipients Metabase suggests](../configuring-metabase/email.md#suggest-recipients-on-dashboard-subscriptions-and-alerts).

#### Slack

For Slack subscriptions, you can set up a subscription for a channel (like #general), or for a single person via their Slack username (not their display name).

You can also send subscriptions to private channels, but that requires additional configuration, see [Sending alerts and subscriptions to private Slack channels](../configuring-metabase/slack.md#sending-alerts-and-subscriptions-to-private-slack-channels).

If you rename the subscribed channel in Slack, you'll need to update the subscription to point to the new Slack channel name.

### Frequency and timing

You can tell Metabase how often it should send the dashboard:

- Hourly
- Daily
- Weekly
- Monthly

You'll need to specify what time of day to send the dashboard, and, for weekly and monthly subscriptions, the day when to send the subscription. Metabase sends subscriptions at the time you pick in your Metabase's [report timezone](../configuring-metabase/localization.md#set-default-instance-report-timezone), or in the server's timezone if no report timezone is set.

### Test subscription

You can click **Send email/Slack now** in subscription settings to send a test email or Slack message (without waiting for regular schedule). This will send a subscription immediately to all subscribers or Slack channels.

We recommend first creating a subscription with a test email/channel, then using **Send email/Slack now** to test it, and once you are satisfied with the subscription, replacing the test email/channel with real recipients and saving the subscription.

### Set filter values for when this gets sent

{% include plans-blockquote.html feature="Dashboard subscription filter customization" %}

You can set filters to apply when Metabase sends the subscription to send "views" of the dashboard to different people. See [Customize filter values for each dashboard subscription](#customize-filter-values-for-each-dashboard-subscription).

### Don't send if there aren't results

If the questions on the dashboard return no results, you can tell Metabase to skip sending the email.

This is helpful for dashboards that are displaying time-limited results (for example, "Survey responses over the last week"), or dashboards that display rare events (like "Latest outage analysis").

## Email attachments

When configuring an email subscription, you can tell Metabase if it should attach results to the email as a file, in addition to displaying the table in the email body.

If you've added filters to your dashboard and set default values for those filters, Metabase will apply those default values to your subscriptions, filtering the results of all questions that are connected to those filters when the subscriptions are sent. To learn more, check out [dashboard filters](./filters.md).

### File format

You can choose between the following file formats:

- .csv
- .xlsx

### Use unformatted values in attachments

If you check this box, Metabase will drop any visualization settings applied to the questions' results (e.g., date formatting) and send only the raw, unformatted results.

### Questions to attach

Here you can specify which questions Metabase should attach results for. If you don't select any questions, Metabase won't send any attachments.

The attached files will include up to 1 048 575 rows by default (Excel's row limit for spreadsheets). If you're self-hosting Metabase, you can adjust this row limit by setting the environment variable [ `MB_ATTACHMENT_ROW_LIMIT` ](../configuring-metabase/environment-variables.md#mb_attachment_row_limit). To change this row limit on your Metabase Cloud instance, you can [contact us](https://www.metabase.com/help-premium) and request a different row limit.

### Send only attachments (no charts)

You can toggle on "Send only attachments (no charts)" if you want to receive just the .csv or .xlsx files without the charts. Remember to select the results you want to attach in "Questions to attach" above the toggle.

## Attach a PDF of the dashboard

To attach a PDF of the dashboard to your subscription, enable the **Attach a PDF of the dashboard** toggle in the subscription settings. When the subscription runs, Metabase generates the PDF and attaches it to the email or Slack message.

The PDF attachment follows the layout of your dashboard. Cards appear in the same arrangement as the dashboard, and each tab starts a new page. Some cards may display differently than they do in your browser. For example, tables that scroll on the dashboard may display all of their columns in the PDF.

Metabase generates the PDF on the Metabase server, which means:

- Generating the PDF can take a minute or more.
- The PDF uses a light theme. It doesn't follow the theme you set in your browser.
- The PDF can differ in small ways from the dashboard in your browser. For example, map legends may display in a different position, and charts with many small segments may hide some labels.

Iframe cards created from a URL display as links. Iframe cards created from embed code display "Unable to render this card".

## Adding multiple subscriptions

You can add multiple subscriptions to a single dashboard. To add a subscription, click on the **+** icon in the dashboard subscription panel.

## Deleting a subscription

To remove a subscription from a dashboard, select the subscription you'd like to remove. At the bottom of the sidebar, select **Delete this subscription**. Follow the instructions on the modal that pops up to confirm you'd like to delete the subscription.

## Viewing existing dashboard subscriptions

{% include plans-blockquote.html feature="Usage analytics" %}

You can view a list of all alerts and dashboard subscriptions that people have set up in your Metabase in **Usage analytics** collection. See [Usage analytics](../usage-and-performance-tools/usage-analytics.md).

## Customize filter values for each dashboard subscription

{% include plans-blockquote.html feature="Dashboard subscription filter customization" %}

You can customize which filter values to apply to each dashboard subscription. That way you can send an email (or Slack message) with the dashboard results to different groups of people, with different dashboard filters applied for each group. You only need to maintain one dashboard, which you can use to send results relevant to each subscriber. For example, send a dashboard filtered for "Marketing" department and "This week" date weekly to a marketing lead, and send the dashboard filtered for all departments and "This quarter" to the CEO.

### Setting filter values

You can set values for each filter on the dashboard. If you have any dashboard filters with default values, you can override those defaults for a given subscription, or leave them as-is.

Here's the sidebar where you can set the filter values:

![Setting a filter value](https://cdn.metabase.com/docs/6fa9dc7b313f406943507d506415a9d7801d9e844f7d20612c602844840a6395/set-filter-values.png?w=2356&h=1626)

The section to call out here is the **Set filter values for when this gets sent**. Here we've set "VT" as the value for the dashboard's State filter to scope results to records from Vermont. We didn't set a value for the Created_At filter, so the subscription will send the results without a filter applied. If you've set a default value for the filter, the subscription will list the value here.

## How permissions work with dashboard subscriptions

If you can't find the **Subscriptions** option on a dashboard, check that:

- Your admin has set up email or Slack.
- The dashboard has at least one card that isn't a text or heading card.
- Your group has the [Subscriptions and alerts](../permissions/application.md#subscriptions-and-alerts) permission (Pro and Enterprise plans).
- You can view every question on the dashboard. If even one question is saved in a collection that you can't view, Metabase hides the option.

See [Notification permissions](../permissions/notifications.md).

## Removing Metabase branding from subscriptions

See [Remove Metabase branding from exports](../questions/exporting-results.md#remove-metabase-branding-from-exports).

## Tables in subscriptions show the first 20 rows

When a dashboard card displays a table (not a pivot table), the subscription shows the first 20 rows of the table, followed by a note like "Showing 20 of 1,250 rows." On self-hosted Metabases, admins can change how many rows the table shows with the [`MB_ATTACHMENT_TABLE_ROW_LIMIT`](../configuring-metabase/environment-variables.md#mb_attachment_table_row_limit) environment variable, up to 100 rows.

To send all of the results, [attach the results as a file](#email-attachments) (email subscriptions only). File attachments have their own [row limit](#questions-to-attach).

## Subscriptions in embedded dashboards exclude links

Since people viewing embedded dashboards likely don't have direct access to your Metabase, Metabase will omit the links to Metabase items in subscriptions sent from embedded dashboards. That way people don't get broken links in their email. See [Embed a dashboard](../embedding/dashboard.md).

## Custom visualizations fall back to the default chart

Nobody's signed in when Metabase renders a subscription, so a card that uses a [custom visualization](../questions/visualizations/custom.md) falls back to the default visualization for its results.

## Further reading

- [Alerts](../questions/alerts.md)
- [Setting up email](../configuring-metabase/email.md)
- [Setting up Slack](../configuring-metabase/slack.md)
- [Usage analytics](../usage-and-performance-tools/usage-analytics.md)
- [Custom visualizations](../questions/visualizations/custom.md)
