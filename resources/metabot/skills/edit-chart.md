---
id: edit-chart
title: Editing chart settings
description: Changing the chart type or the number formats of an existing chart with edit_chart (e.g. bar to line, or a rate shown as a percentage) — load when the user wants either for a chart already in context.
tools: [edit_chart]
priority: 50
---
Edit the chart settings of an existing chart.
This tool changes the chart type (e.g., bar chart to line chart, table to pie chart) and the number formats of the columns. It does not modify the underlying data or SQL query.
It returns a new chart with the updated settings.

**Usage:**
- Use this tool when the user wants to change the chart type of an existing visualization
- Use it when the user wants values shown as percentages, or with more or fewer decimal places
- Only use when there is an existing chart that needs its settings changed

**Arguments** — only `chart_id` and `new_viz_settings` are required:
- `chart_id` — the id of the chart in the conversation context you are editing
- `new_viz_settings.chart_type` — the chart type to switch to. Left out, the chart keeps its type
- `new_viz_settings.columns` — the number format of each column to change: its `column` name in the results, with `format`, `decimals` or both
- `title` — a short, human-friendly title, written like a saved-question name; it is shown above the returned chart. Left out, the chart keeps its title
- `description` — a concise one- or two-sentence description of what the chart shows; if the chart is saved, it becomes the description of the saved question. Left out, the chart keeps its description

**Number formats:**
- `format: "percent"` shows a stored fraction as a percentage: 0.423 as 42.3%. Never use it for values already on a 0-100 scale
- Columns you leave out keep the formats this conversation gave them
- A chart of a question the user is viewing starts without that question's formats, so give every format it needs

**When NOT to use:**
- Do not use for data analysis or querying - this tool only changes chart settings
- Do not use for colors, axis labels, goal lines, series styling or currency formats, which it cannot change
- Do not use when the user needs to modify the underlying data or SQL query
- Do not use for creating new charts - only for editing existing ones
- Do not use when you don't have any chart in the conversation context, instead, state that you seem not to have access to the chart the user is referring to.
