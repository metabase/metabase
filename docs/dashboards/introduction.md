---
title: Introduction to dashboards
summary: Create dashboards, add questions to them, duplicate dashboards, see a dashboard's YAML representation, and get tips on building helpful dashboards.
redirect_from:
  - /docs/latest/users-guide/07-dashboards
---

# Introduction to dashboards

![Interactive dashboard](https://cdn.metabase.com/docs/06b9c02a076be26d1ddf54a64b42738665bf3b2172c561fbea79019d5ec8bb90/interactive-dashboard.png)

## What is a dashboard?

**Dashboards** group a set of questions into tabs on a single page. You can think of dashboards as shareable reports that feature a set of related questions. You can set up [subscriptions to dashboards](./subscriptions.md) via email or Slack to receive the exported results of the dashboard's questions.

A dashboard comprises a set of cards arranged on a grid. These cards can be:

- [Questions](../questions/introduction.md). You can add questions from collections, or saved questions directly to a dashboard.
- [Text and header cards](./dashboard-cards.md#adding-headings-or-descriptions-with-text-cards)
- [Iframe cards](./dashboard-cards.md#iframe-cards)
- [Link cards](./dashboard-cards.md#link-cards)

You can add [filter widgets to dashboards](./filters.md) that filter data identically across multiple questions, and [customize what happens when people click on a chart or a table](./interactive.md).

You can make as many dashboards as you want. Go nuts.

## Example dashboard

Every new Metabase comes with an example dashboard, **E-commerce insights**, in the **Examples** collection (though your admin can turn off or delete the examples). The example dashboard is yours to explore and play with.

## How to create a dashboard

{% include youtube.html id='W-i9E5_Wjmw' %}

1. In the top right of the screen, click the **+ New** > **Dashboard**.
2. Give your new dashboard a name and a description.
3. Choose which [collections](../exploration-and-organization/collections.md) the dashboard should go in.
4. Click **Create**, and Metabase will take you to your shiny new dashboard.
5. Next, you'll need to add some questions (charts) to the dashboard, see [Adding or saving questions to the dashboard](#adding-or-saving-questions-to-a-dashboard).

## Adding or saving questions to a dashboard

To get some charts on a dashboard, you'll need to [create questions](../questions/introduction.md) (Metabase word for chart or query) and then add them to the dashboard.

You can add questions that are saved to collections, or save questions directly to a dashboard.

### From a dashboard

When editing a dashboard, you can add a question by clicking the **+** icon in the top right. You can add a chart from a new question, SQL/native query, or an existing question.

You can't add questions that are saved to other dashboards. If you want to add a question to multiple dashboards, you should save that question to a collection. Alternatively, if the questions don't need to stay in sync, you could duplicate a question, and save that duplicate to your dashboard. Just keep in mind that changes to one question won't affect the duplicate question.

### From a question

When creating or editing a question, you can [save the question directly to a dashboard](../questions/introduction.md#saving-questions-to-dashboards). That question can only be used by that dashboard.

### Adding a question saved to a collection

To add a question saved to a collection to a dashboard, visit the question and click on the three-dot menu (**...**) at the top right and select **Add to dashboard**. You can also [browse questions from dashboard edit mode](#from-a-dashboard).

Adding a question to a dashboard does not save the question to the dashboard.

If a question is saved to your personal collection, you'll only be able to add that question to dashboards _in_ your personal collection. If you want to add the question to a dashboard in a public collection, you'll need to move your question out of your personal collection.

## Duplicating a dashboard

If you don't want to build a dashboard from scratch, or want to experiment by making changes to an existing dashboard without affecting the original, you can **duplicate** an existing dashboard.

To duplicate a dashboard, click on the **...** menu in the upper right of the dashboard, and select **Duplicate**.

By default, Metabase will create a new dashboard, with copies of the questions in the original dashboard (including the dashboard's tabs). Metabase will save the duplicated questions either to the target collection, or to the duplicated dashboard, depending on where the original questions were saved.

Duplication only includes the dashboard, its card layout, filters, and (optionally) the questions. What's not copied: dashboard subscriptions, actions, or any sharing or embedding data settings. For example, if you copy a dashboard that has been made public, that copied dashboard will not be public by default.

## Tips on creating helpful dashboards

To make a great dashboard, you first need to decide what you want the dashboard to tell about your data. What questions will give you insight into what you want to know? It helps to think of a topic or theme for your dashboard — something like “customer satisfaction,” or “second quarter sales goals.”

Some tips:

- **Emphasize the most important questions**. To draw people’s attention to what matters most, place the most important saved question cards near the top of the dashboard, and/or make them bigger than the other cards.
- **Keep dashboards focused**. If you have more than 10 cards on a dashboard, think about breaking the dashboard into two separate ones. You don't want to overwhelm people with too much information, and each dashboard should revolve around one theme or topic. Remember — you can make as many dashboards as you want, so you don’t have to cram everything into just one.
- **Add filters to your dashboard**. [Adding filters](./filters.md) to dashboards makes them more useful. For example, instead of your dashboard being full of questions that are restricted to a specific time span, you can make more general questions and use dashboard filters to change the time span you're looking at.
- **Make your dashboards interactive.** [Customize what happens when users click on a chart or table in your dashboard](./interactive.md).

## Dashboard representation

{% include plans-blockquote.html feature="Serialization" %}

When you export a dashboard with [serialization](../installation-and-operation/serialization.md) or [Git integration](../data-modeling/semantic-layer/git-integration.md), Metabase writes the dashboard as a YAML file, called a [representation](../installation-and-operation/representations.md). You can review changes to the file in a pull request, or have an [AI agent](../ai/agent-driven-development.md) edit it.

This dashboard has a [metric](../data-modeling/semantic-layer/metrics.md#metric-representation), a [question](../questions/introduction.md#question-representation), and a date filter that's connected to the question. The example leaves out optional keys that are empty:

```yaml
name: Orders overview
entity_id: Tk5mP9wSd1VxEb8zNq3Ga
creator_id: person@example.com
width: fixed
parameters:
  - id: 8f14e45f
    name: Date
    slug: date
    type: date/all-options
    sectionId: date
dashcards:
  - entity_id: Lr7cZ2hYf6TuWi0oJp4Kx
    card_id: Bz4rY7pGc2JhUo9sDf1Ei
    row: 0
    col: 0
    size_x: 6
    size_y: 6
  - entity_id: Ny1gQ8aMv3BsRe5dXk9Uc
    card_id: Wd3nT8xKq5LmZ1vRb7YcP
    row: 0
    col: 6
    size_x: 18
    size_y: 6
    parameter_mappings:
      - card_id: Wd3nT8xKq5LmZ1vRb7YcP
        parameter_id: 8f14e45f
        target:
          - dimension
          - - field
            - - Sample Database
              - null
              - ORDERS
              - CREATED_AT
            - base-type: type/DateTime
          - stage-number: 0
serdes/meta:
  - model: Dashboard
```

- **`parameters`**: The dashboard's filters.
- **`dashcards`**: The cards on the dashboard. `card_id` is the entity ID of the question, model, or metric that the card shows. Each question, model, or metric has its own file.
- **`row`, `col`, `size_x`, and `size_y`**: The card's position and size on the dashboard's grid, which is 24 columns wide. Rows and columns count from 0.
- **`parameter_mappings`**: Connects a filter to a card. `parameter_id` matches the `id` of the filter, and `target` is the field to filter.

For every key you can use, including tabs, text cards, and click behavior, see the [full specification](../installation-and-operation/representations.md#full-specification).

## Further reading

- [Dashboard cards](./dashboard-cards.md)
- [Dashboard layout](./dashboard-layout.md)
- [Using dashboards](./using-dashboards.md)
- [Dashboard filters](./filters.md)
- [Interactive dashboards](./interactive.md)
- [Dashboard charts with multiple series](./multiple-series.md)
- [Dashboard subscriptions](./subscriptions.md)
- [Making dashboards faster](https://www.metabase.com/learn/metabase-basics/administration/administration-and-operation/making-dashboards-faster)
