---
title: "Explore dashboards"
summary: "How to see, download, and explore the data behind dashboards and questions in Metabase"
---

# Explore dashboards

Dashboards and questions are the main way you get to data that someone has already prepared for you in Metabase. A dashboard isn't just something to look at, but a tool to explore data and answer your own questions.

Don't be scared to click on things or change filters, your changes will not affect what other people are seeing.

## Get an overview first

A dashboard is a collection of data views, usually with shared filters that let you pick which data you want to see. Familiarize yourself with what the dashboard shows by looking through its elements:

- **Dashboard title**: tells you what the dashboard is about.
- **Tabs**: some dashboards split their content across several pages. Click a tab to switch between them.
- **Filters**: select the subset of the data that the dashboard shows. More on those [below](#filter-the-dashboard-to-focus-on-the-data-you-care-about).
- **Cards**: the charts, tables, and numbers that make up the dashboard.

*** IMAGE HERE: annotated dashboard, similar to Abed's presentation ***

When you first open a dashboard, skim the titles of all its cards to get a sense of what's on it. For example, a dashboard about a subscription business might have cards for accounts by plan type, invoices by month, the distribution of customer feedback ratings, and a table of customers with more details. You can scroll through tables both vertically and horizontally to see more rows and columns.

## Hover over chart elements to see exact numbers

Hover over any element of a chart to see the numbers behind it. On a bar chart, hovering over a bar shows its value, like how many accounts are on a particular plan. On a line chart, hovering over a point shows its value plus the change from the previous point, like the change from the previous month.

## Click a card title to open the question behind it

Each card on a dashboard is a [question](../questions/introduction.md), which is what Metabase calls a query plus its visualization. Click a card's title to open that question.

*** IMAGE: question view ***

To get back to the dashboard, click the back arrow at the top left of the page.

*** IMAGE: back arrow ***

The question view has many more options than the dashboard, like summarizing the data in different ways, changing the chart type, and editing the query. See [Ask a question](./ask-a-question.md) to learn more.

## Click a chart to see the records behind it

*** IMAGE: click-menu ***

To see the individual records behind a part of a chart, click on it. For example, to see a list of customers on the Premium plan, click the Premium bar in the accounts-by-plan chart. In the menu that pops up, pick the first option to see these records. Metabase opens a table with all the matching records.

To copy the table to your clipboard or download it as a CSV, Excel, or JSON file, click the **Download** icon at the bottom right. See [Exporting results](../questions/exporting-results.md).

Click the back arrow at the top left to return to the dashboard.

What you see in the click menu depends on the chart and the data. See [Drill-through](../questions/visualizations/drill-through.md) for all the options.

## Filter the dashboard to focus on the data you care about

Filters at the top of the dashboard narrow down the data that all connected cards show.

1. Click a filter, like **Plan**.
2. Select one or more values, like **Business** and **Premium**.
3. Click **Apply filter**.

*** IMAGE: filter close-up ***

The cards connected to that filter update to show only the data you selected. For example, the accounts-by-plan bar chart now shows only two bars, and the invoices line chart shows only invoices from those plans.

Filters only change what you see. Other people looking at the same dashboard still see their own filter values.

To remove a filter, click the **x** next to its value.

You can use several filters at once. For example, set the **Plan** filter to **Basic** and the **Invoice date** filter to the previous 12 months, and the dashboard will show only invoices from the last 12 months for customers on the Basic plan.

Learn more in [Use dashboard filters](./dashboard-filters.md).

## Dashboard filters carry over into questions

When you click a card's title while filters are active, the question opens with those same filters applied. You'll see them at the top of the question, for example "Plan is Basic" and "Date received: Month in the previous 12 months".

*** IMAGE: side-by-side of dashboard and question filters ***

You can change these filters in the question view:

- **Remove a filter**: click the **x** on it. If you remove the plan filter, for example, the question shows invoices for all plans again.
- **Change a filter**: click it to edit its values. The date filter options look a little different from the dashboard's, but they work the same way, and you get a few extra options, like picking the previous six months.

Changes you make to filters in the question view don't affect the dashboard. When you click the back arrow, the dashboard still has the filters you set there.

## Select a range on a time series chart to filter by time

In the question view, you can create a date filter by clicking and dragging across a range on a time series chart, like a line chart of invoices by month. Metabase adds a filter for that range and updates the chart.

If you can't do this on a question, you may not have [permissions](../permissions/data.md) to explore the underlying data. Ask your Metabase admin.

## Explore further

Dashboards allow you to answer your own questions, beyond what the person who made them even planned for. 

## Further reading

- [Ask a question](./ask-a-question.md)
- [Use dashboard filters](./dashboard-filters.md)
- [Create a dashboard](./create-dashboards.md)
- [Interactive dashboards](../dashboards/interactive.md)
- [Drill-through](../questions/visualizations/drill-through.md)
