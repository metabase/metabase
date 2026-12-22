---
title: "Explore dashboards"
summary: "How to see, download, and explore the data behind dashboards and questions in Metabase"
---

> Prefer to learn with an AI agent? Check out the [Learn Metabase Claude skill](https://www.metabase.com/learn/cheat-sheets/claude-skill-learn-metabase).

{% include youtube.html id='Qi1hvHCgfbg' %}

# Explore dashboards

Dashboards and questions are the main way you get to data that someone has already prepared for you in Metabase. A dashboard isn't just something to look at, but a tool to explore data and answer your own questions.

Don't be scared to click on things or change filters, your changes will not affect what other people are seeing.

## Get an overview first

A dashboard is a collection of data views, usually with shared filters that let you pick which data you want to see. Familiarize yourself with what the dashboard shows by looking through its elements:

- **Dashboard title**: tells you what the dashboard is about.
- **Tabs**: some dashboards split their content across several pages.
- **Filters**: select the subset of the data shown on the dashboard.
- **Cards**: the charts, tables, and numbers that make up the dashboard.

![The top of a dashboard, showing its title, tabs, filters, and a few cards](https://cdn.metabase.com/docs/d1c9f1080bcddd289c5188c32c33bf201b42fb358cbeac22b07d8d35eb9c2eda/dashboard-overview.png?w=1800&h=1200)

When you first open a dashboard, skim the titles of all its cards to get a sense of what's on it. For example, a dashboard about a subscription business might have cards for accounts by plan type, invoices by month, the distribution of customer feedback ratings, and a table of customers with more details.

## Hover over chart elements to see exact numbers

Hover over any element of a chart to see the numbers behind it. On a bar chart, hovering over a bar shows its value, like how many accounts are on a particular plan. On a line chart, hovering over a point shows its value plus the change from the previous point, like the change from the previous month.

## Click a card title to open the question behind it

Each card on a dashboard is a [question](../questions/introduction.md), which is what Metabase calls a query plus its visualization. Click a card's title to open that question.

![The question view showing a single chart based on a database query](https://cdn.metabase.com/docs/9aaf34554a2c60d0a24d4f7d25ed7d19a87fcf289f8d5abf2c2df012f4d1a45f/question-view.png?w=1583&h=1236)

To get back to the dashboard, click the back arrow at the top left of the page.

![The back arrow in the top left of a question leads back to the dashboard](https://cdn.metabase.com/docs/802b5f7f9064e4267bbc5ed34df88aefd799a8da288b98a5b5fc6058108b55f0/back-arrow.png?w=658&h=206)

The question view has many more options than the dashboard, like summarizing the data in different ways, changing the chart type, and editing the query. See [Ask a question](./ask-a-question.md) to learn more.

## Click a chart to see the records behind it

![To see the records behind a chart, click a chart element to bring up this menu](https://cdn.metabase.com/docs/03661781d6e363043b3b3664e125fd8f16127b47a7574bbc35e36534bba8ab06/see-chart-records.png?w=600&h=490)

To see the individual records behind a part of a chart, click on it. This opens up a menu with the first option to see these records. When you select this option, Metabase opens a table with all the matching records.

To copy the table to your clipboard or download it as a CSV, Excel, or JSON file, click the **Download** icon at the bottom right. See [Exporting results](../questions/exporting-results.md).

Click the back arrow at the top left to return to the dashboard.

You can also access all the data shown on a dashboard card by clicking the **...** menu in its top right corner.

## Filter the dashboard to focus on the data you care about

Filters at the top of the dashboard narrow down the data that all connected cards show.

1. Click a filter, like **Plan**.
2. Select one or more values, like **Business** and **Premium**.
3. Click **Add filter**.

![Use a filter to narrow down what is shown on the dashboard](https://cdn.metabase.com/docs/0a3562426bed24eb85a94c4c940a586e6f29e1b7f98abdea91477f96173d76c7/filter-panel.png?w=678&h=658)

The cards connected to that filter update to show only the data you selected. For example, the accounts by plan bar chart now shows only two bars, and the invoices line chart shows only invoices from those plans.

Filters only change what you see. Other people looking at the same dashboard still see the data based on their own filter settings. So don't be afraid to use filters, you're not getting in the way of other people using the same dashboard!

To remove a filter, click the **x** next to its value.

You can use several filters at once. For example, set the **Plan** filter to **Basic** and the **Invoice date** filter to the previous 12 months, and the dashboard will show only invoices from the last 12 months for customers on the Basic plan.

Learn more about filters in [Use dashboard filters](./dashboard-filters.md).

## Dashboard filters carry over into questions

When you click a card's title while filters are active, the question opens with those same filters applied. You'll see them at the top of the question, for example "Plan is Basic" and "Date received: Month in the previous 12 months".

![Filters on a dashboard (top) and question (bottom)](https://cdn.metabase.com/docs/159bc1f0757e2fc796927a3c05cea4a96f865380ec4ac16f82b86cb6f4e820f9/filter-comparison.png?w=986&h=578)

You also can change these filters in the question view:

- **Remove a filter**: click the **x**. If you remove the plan filter, for example, the question shows invoices for all plans again.
- **Change a filter**: click it to edit its values. The date filter options look a little different from the dashboard's, but they work the same way.

Changes you make to filters in the question view don't affect the dashboard (unless you save them). When you click the back arrow, the dashboard still has the filters you set there.

## Explore further

Dashboards allow you to answer your own questions and explore data, beyond what the person who made them even planned for. Try it on your dashboards!

## Further reading

- [Ask a question](./ask-a-question.md)
- [Use dashboard filters](./dashboard-filters.md)
- [Create a dashboard](./create-dashboards.md)
- [Interactive dashboards](../dashboards/interactive.md)
- [Drill-through](../questions/visualizations/drill-through.md)
