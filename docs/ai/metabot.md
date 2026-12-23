---
title: Metabot - Metabase's AI assistant
summary: Metabot is Metabase's AI assistant that helps you analyze data, create charts, write SQL, fix errors, and find content.
---

# Metabot - Metabase's AI assistant

![Meet Metabot](https://cdn.metabase.com/docs/8fcb6a83049ef49579228873f810ca127a7ba2ef7fdb71d1bffda4ecb713d5db/metabot.png)

Metabot helps you analyze your data by creating charts from natural language, generating SQL queries, fixing query errors, and analyzing existing visualizations.

Metabot is available on every Metabase plan.

## Set up Metabot

To set up Metabot, see [Metabot settings](./settings.md).

## What Metabot can do

Here's a non-exhaustive list of things Metabot can help with:

- [Answer data questions asked with natural language](#ai-exploration).
- [Generate and rank many charts from a prompt](./research.md).
- [Create a chart using the query builder](#how-metabot-uses-the-query-builder) from a natural language query.
- [Generate SQL in the native editor](../questions/native-editor/writing-sql.md) from natural language. (Currently, only SQL is supported.)
- [Edit SQL directly in the native editor](#inline-sql-editing).
- [Write a summary or grouping formula in the summarize sidebar](#generate-formulas-in-the-summarize-sidebar).
- [Analyze a chart](#analyze-charts-with-metabot).
- [Fix errors in SQL code](#have-metabot-fix-sql-queries).
- [Create and edit dashboards](#create-and-edit-dashboards-with-metabot).
- [Generate charts in documents](../documents/introduction.md)
- [Answer questions from Slack](./metabot-slack.md).

Like with all generative AI, you'll always need to double-check results.

## The Metabot chat sidebar

![Metabot chat sidebar](https://cdn.metabase.com/docs/37c9605587811149238c8037ca680eac12d16b784e0c33fe54069fd5ddb35b99/metabot-conversation-sidebar.png)

There are multiple ways to start a chat with Metabot:

- Type cmd+e on Mac, ctrl+e on Windows, to open up the [chat sidebar](#the-metabot-chat-sidebar).
- Click the Metabot icon in the top right.

You can chat with Metabot (though predictably, it's only interested in helping you answer questions about your data).

Metabot will keep the context of the current question with each new prompt. Only the current conversation history is saved (you can scroll up to see it). If you start a new chat, Metabase will discard the previous conversation, so be mindful when resetting the conversation.

Some tips:

- Give Metabot as much context as you can. If you know the table or fields you want to query, tell Metabot.
- Whenever you want Metabot to do something completely different, you should reset the conversation, as Metabot might find that irrelevant historical context to be confusing.
- Once Metabot creates a question for you, you can follow up with more questions or take over yourself. You can drill through the chart or step into the editor to tweak the query (both in the query builder and the SQL editor).
- Metabot works best with English prompts. While it might understand other languages, you'll get the most reliable results by asking your questions in English.
- Define domain-specific terms in the [glossary](../data-modeling/semantic-layer/glossary.md) to help Metabot understand your organization's terminology.

### Metabot response menu

Hover over Metabot's response to:

- Copy the response.
- Give thumbs-up/thumbs-down [feedback on responses](#giving-feedback-on-metabot-responses). If you upvote a response, you can optionally add feedback. If you downvote a response, you can optionally add details about what went wrong.
- Re-run the prompt with Metabot. This is useful if you've updated the chart or just want to have Metabot take another pass (since AI responses aren't deterministic, Metabot may give a different response on another run).

## Analyze charts with Metabot

![Metabot analyzes a chart](https://cdn.metabase.com/docs/441435cacd3dbb0533b2258b4b26a30637e7b0c0411ff9a86125bc00008afd3a/metabot-response.png)

When viewing a question, open the [chat sidebar](#the-metabot-chat-sidebar) and ask Metabot to analyze the chart.

When viewing a table of results, ask Metabot in the chat to analyze the table, and it will produce an [X-ray](../exploration-and-organization/x-rays.md) of the results.

You can also ask Metabot to tell you about specific tables in your database.

## How Metabot uses the query builder

When you ask Metabot to create a chart from natural language, it first looks for existing questions that might answer your request. If it finds a relevant question, it'll point you to that instead of creating something new. Otherwise, Metabot will use the [query builder](../questions/query-builder/editor.md) to create a new chart for you.

Metabot is not magic, and it's [still learning Metabase and the query builder](#current-limitations).

## Metabot in the native editor

![Metabot will generate SQL from a highlighted prompt in natural language](https://cdn.metabase.com/docs/6ccc54133b8a5b8719044a399b3d190d3a7241c8cf97fa6feb57ab3cc3c2bd97/generate-sql-from-natural-language-prompt.png)

To have Metabot generate SQL for you:

1. Open the [SQL editor](../questions/native-editor/writing-sql.md).
2. Select the database you want to query.
3. Type cmd+e on Mac, ctrl+e on Windows, to open up the [chat sidebar](#the-metabot-chat-sidebar).
4. Ask it to "Write a SQL query that..." and type your prompt.

Metabot will generate the SQL for you, but it won't run the query. This gives you a chance to inspect the code before running it.

If you don't specify a specific table in a natural language question, Metabot will only check the first 100 tables in the currently selected database. If your question pertains to tables other than those first 100 tables, Metabot may hallucinate the tables it needs, and the query will fail.

## Have Metabot fix SQL queries

![Metabot can try and fix SQL query errors](https://cdn.metabase.com/docs/132f9fa1a678b74c529f8bc1f022358c9dc743b96ab1451bd652ba676b108742/have-metabot-fix-it.png)

When you get an error in a SQL query, you can click the **Have Metabot fix it** button, and Metabot will try to correct the query. You can also ask Metabot to fix your SQL in the chat.

## Inline SQL editing

![Using inline SQL editing](https://cdn.metabase.com/docs/499a41248401557c16ba09c3256de5fd666e758a055238ee858b9a0b6a929131/inline-sql.png)

You can ask Metabot to generate or edit code in the SQL editor, without using the [chat sidebar](#the-metabot-chat-sidebar):

1. Open the [SQL editor](../questions/native-editor/writing-sql.md).
2. Press **Cmd+Shift+I** (Mac) or **Ctrl+Shift+I** (Windows).
3. Enter one or more tables.
4. Type a prompt describing the query you want to write.
5. Click **Generate** to create the SQL.
6. Accept or reject the change. Always review the code before running it (AI is not magic).

You can also edit existing SQL. Place your cursor in the query, press **Cmd/Ctrl+Shift+I**, and describe the change you want to make (like "add a filter for orders from this year"). Metabase will suggest edits that you can accept or reject.

### Metabot can reuse your SQL snippets

When you use inline SQL editing or click **Have Metabot fix it**, Metabot can look up your [snippets](../questions/native-editor/snippets.md) and reference them in the query, like `{% raw %}{{snippet: active customers}}{% endraw %}`. Save your team's definitions as snippets, so that Metabot can reuse the definitions instead of guessing.

To have Metabot use a specific snippet, mention the snippet by name in your prompt. Metabot can only use snippets that you have [permission](../permissions/snippets.md) to view.

In the [chat sidebar](#the-metabot-chat-sidebar), Metabot can't look up snippets.

## Generate formulas in the summarize sidebar

When you summarize or group in the [summarize sidebar](../questions/query-builder/summarizing-and-grouping.md), you can describe the formula you want, and Metabot will write it:

![Generate a formula in the summarize sidebar](https://cdn.metabase.com/docs/977c242b840c4a7ba3d09bee0a61b417d2c83327a43164fa456dda2c0e35756e/generate-formula.png)

1. In the **Summarize by** or **Group by** box (**Values**, **Rows**, or **Columns** in a pivot table), type a description, like "revenue per customer."
2. If no column or metric matches what you typed, select **Generate**, followed by your description.
3. Check the result. In **Summarize by** and **Values**, Metabot adds an aggregation. In the other boxes, Metabot adds a custom column. If the formula Metabot wrote doesn't work, Metabase opens it for editing so you can fix it.

To see the **Generate** option, [Metabot must be on](./settings.md#enable-metabot), and the [mini model](./settings.md#mini-model), which runs this feature, must have a connected AI provider. On Pro and Enterprise plans, your group also needs **AI features** and **Chat and NLQ** in [AI feature access](./usage-controls.md#ai-feature-access). Descriptions can be up to 500 characters. The option isn't available when the query has more than 200 columns, metrics, or measures.

## Create and edit dashboards with Metabot

In the [chat sidebar](#the-metabot-chat-sidebar), ask Metabot to build a dashboard, change one, or move one to the trash. For example, "Create a dashboard about customer churn," or "Add the Orders by month question below the Revenue chart on this dashboard." "This dashboard" means the dashboard you have open.

![Metabot creates a dashboard about revenue by product category, and the dashboard opens next to the chat sidebar](https://cdn.metabase.com/docs/7254ea61e0f08f5933ea1b53e9fb7ab9381bd25faeec7d59cb4664fca315f308/metabot-creates-dashboard.png)

Metabot can:

- Create a blank dashboard, or a dashboard about a topic. For a topic, Metabot picks the charts and adds them all at once.
- Add saved questions, models, and metrics, or charts from your conversation. Metabot saves each chart from the conversation as a question on the dashboard.
- Add text cards, headings, and link cards.
- Move, resize, replace, and remove cards.
- Add, rename, reorder, duplicate, and remove tabs, and move cards between tabs.
- Add, change, and remove filters, and connect them to cards or disconnect them.
- Rename a dashboard, change or remove its description, and move it to another collection.
- Move a dashboard to the trash, or restore it.

Metabot can't add iframe cards or action buttons, or change a card's visualization settings or click behavior.

Metabot saves each change right away, without asking you to confirm it. Metabot puts a new dashboard in your personal collection, unless you name a collection. When Metabot places or resizes a card over other cards, it pushes those cards down, as the dashboard editor does.

Metabot can only change dashboards that you can edit. On Pro and Enterprise plans, your group also needs **Other tools** in [AI feature access](./usage-controls.md#ai-feature-access).

After each change, Metabot tells you what it changed, and links to the dashboard. In the chat sidebar, Metabase opens the dashboard when Metabot finishes its reply, unless Metabot moved it to the trash. If you already have the dashboard open, it reloads to show the change, unless you're editing the dashboard.

![Metabot adds a product category filter to the open dashboard, and lists the cards it connected the filter to](https://cdn.metabase.com/docs/d293cc1fa00908524f74478bb8d0fb178a5d3a9728c629b5e0669d23f9a1078e/metabot-edits-dashboard.png)

Metabot also tells you when a change affects more than the cards you asked about:

- **Replacing a card**: The new card loses the old card's filter connections. Metabot tries to connect the filters again, and tells you which ones it couldn't connect.
- **Removing a filter**: Metabase archives the [dashboard subscriptions](../dashboards/subscriptions.md) that use the filter, and Metabot names the ones you can see. Restoring an earlier version of the dashboard doesn't bring those subscriptions back.

To undo most changes, restore an earlier version of the dashboard from its [history](../exploration-and-organization/history.md). To bring back a dashboard that Metabot moved to the trash, [restore it from the trash](../exploration-and-organization/delete-and-restore.md).

## Navigating after Metabot creates a chart

If Metabot creates a query or takes you to a new item but you want to return to the previous screen, you can navigate using your browser's back button.

You can also save any chart that Metabot creates to a dashboard or collection.

## AI exploration

![AI exploration](https://cdn.metabase.com/docs/801e7715546d3b0edc67d308d0fd947ffa16907e36c4a10dc4e9eacb00b98e4d/ai-exploration.png)

Use **AI exploration** to start a new conversation with Metabot when you don’t already have a chart, question, or query to work from.

Open it from **+ New → AI exploration**, then ask a question or pick one of the suggested prompts.

When answering questions in AI exploration, Metabot searches a limited set of content instead of your entire Metabase. Admins can set a **Collection for natural language querying** to scope AI exploration to a specific collection and its subcollections. You can still refer to content outside that scope by explicitly @-mentioning it in your prompt. See [Metabot AI settings](../ai/settings.md) for more details.

To ask a broad question and have Metabase generate and rank many charts at once, click **Research** in the top right of the AI exploration page. See [Research](./research.md) for more details.

## Current limitations

Metabot is getting smarter all the time, but there are some things it can't do yet:

- **SQL variables.** Metabot can't generate SQL queries that include [SQL parameters](../questions/native-editor/sql-parameters.md) (like filters or field filters).
- **Goal lines.** Metabot can't add [goal lines](../questions/visualizations/visualization-settings/goal-lines.md) to charts.
- **Chart formatting.** Metabot can't change visualization settings like colors, axis labels, or number formatting.
- **Managing alerts.** [Metabot in Slack](./metabot-slack.md) can create alerts and dashboard subscriptions, but can't modify or delete existing ones.
- **Search.** Metabot can only search for tables, metrics, questions, models, and dashboards. It can't discover segments, measures, documents, collections, actions, or indexed entities on its own — but it can use segments and measures in ad-hoc queries (for example, filtering by a segment).

## Metabot in Slack

Slack Metabot directly or @mention it in a channel to ask questions about your data. See [Metabot in Slack](./metabot-slack.md).

## Giving feedback on Metabot responses

When you hover over Metabot's responses, you'll see options to give feedback.

Thumbs up are just as helpful as thumbs down. If you give a thumbs down, you can optionally provide more details about the issue and set an issue type:

- UI bug
- Took incorrect actions
- Overall refusal
- Did not follow request
- Not factually correct
- Incomplete response
- Other

> On [Pro and Enterprise plans](https://www.metabase.com/pricing), admins can see your feedback along with the conversation. On Metabase Cloud, Metabase (the company) can see your feedback too. See [AI privacy](./privacy.md#who-can-see-your-feedback).
