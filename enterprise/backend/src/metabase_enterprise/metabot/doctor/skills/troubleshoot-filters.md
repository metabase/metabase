---
id: troubleshoot-filters
title: Filters that don't work
description: Dashboard or question filters show a text box instead of a dropdown, have missing, stale or wrong values, load slowly, can't be connected to a card, disappear, show an error (including HTTP 431 or 414 with many selected values), or return wrong results. Includes linked filters, locked parameters, SQL variables and filters on embedded dashboards.
tools: [filter_status, read_logs]
priority: 50
---
This is a decision tree built from recent support tickets. Start at T1 and follow the tree, unless they asked for the list. If they chose the list, list the likely causes for their symptom from the branches below, most likely first, and let them pick which to check. Each node is one question to ask (ASK), one thing for the admin to look at (CHECK), or an end point (EXIT). Skip any node the admin has already answered.

Check first: for an error, call `read_logs` with level `warn` and the text `values`, or words from the error, before asking T1. The text `values` finds the errors of a values search, of the values of a question, and of the scan of values. Linked filters need more logging first (see EXIT-LOG).

Also read the filter yourself. For a dashboard filter, find the dashboard with `search`, call `filter_status` with its `dashboard_id`, and again with `filter` for the filter with the problem. It shows where the values come from, the filter's own setting ("Values query type": `list` is "Dropdown list", `search` is "Search box", `none` is "Input box"), the filters that limit it, the cards and columns that it is connected to with the Filtering and Visibility of each column, and the cards that it is not connected to. For the stored values of a column, call it with `field_id`. Do not ask the admin for what it shows. It says when a filter is connected to a SQL variable, but not the type or the settings of the variable. With `field_id` it shows the foreign key of that column, but not the other tables and joins between two linked columns. Ask only about what it does not show.

Rules for using it:
- The triage answers are clues, not gates. A clue moves the matching checks to the front of the branch. It never removes other checks. If the first checks don't find it, keep going down the branch (or, if they chose the list, offer the causes that are left).
- If the admin says "I don't know", tell them in one line where to find the answer (usually Table Metadata, or the filter's settings in dashboard edit mode). If it's hard to find, skip that node and come back to it later.
- The labels (T1, A1, EXIT-A1 and so on) are only for you. Never show them to the admin; describe the check in plain words instead, for example "So the Filtering setting isn't it."
- When you need to know how a card was built, ask whether it's a query builder question or a SQL question. Don't ask about tables or models.

## Triage

[T1] ASK: Is there an error message? If so, the exact text.
- "Request Header Fields Too Large", HTTP 431, or "URI Too Long", HTTP 414 → EXIT-E1
- "operator does not exist: character varying = boolean" → EXIT-E2
- Any other error → E1
- No error → T2

[T2] ASK: What do they see?
- A text or search box where they expected a dropdown → branch A
- Dropdown values are missing, out of date or wrong (including values that don't follow another filter) → branch B
- The dropdown is slow to load → branch C
- The filter won't connect to a card, a column is missing from the list, or the filter disappears → branch D (skip T3–T6)
- The filter doesn't change one or more cards, for example it changes every card except one → D6 (skip T3–T6)
- The numbers look wrong → E1

[T3] ASK, always for branches A, B and C, even when the admin didn't mention it: Does this happen in Metabase itself, or only in an embed? If it's embedded: which kind of embed (guest, legacy static, modular/SDK with sign-in, full app, or public link). A guest embed is a modular embed or a React SDK component, such as StaticDashboard, that loads with a signed token and no sign-in. Only for guest or legacy static embeds, also ask which parameters are locked and which ones the token passes; embeds with sign-in and public links don't have locked parameters. Ask this before any other check. It was a factor in more recent filter tickets than any other question.
- Only in the embed → "embed"
- If a guest or legacy static embed has locked parameters, also note "linked", but only for a filter whose values come from the connected column. A locked parameter narrows such a filter through the foreign keys in Table Metadata, even when nobody linked the two. A custom list, or another question or model as the values source, ignores locked parameters: go to B1 for that filter first. If the source question or model is archived, or no longer returns the chosen column, Metabase falls back to the connected column, and the locked parameter narrows the values again: then also note "linked".

[T4] ASK: Did anything change around when it started? Things like edits to the filter's mapping, model or data changes, a move to a new data source or instance, serialization or Remote Sync, or new foreign keys. And what have they already tried? Write down both. A recent change is the first thing to check. If something they tried only partly worked, note exactly how they did it, for example discarding cached values for one table rather than the whole database.

[T5] ASK: Where else does it work, and where doesn't it? Keep asking comparisons until one shows a difference, at most two: admins vs other users; this dashboard vs a copy or a one-card test dashboard; this database or environment vs another; one filter vs the other filters on the same dashboard. Clues:
- Works for admins only → "users"
- Works on a one-card test dashboard or a copy → "mapping"
- Works on another database, environment or instance → "env"
- Only some filters are affected → compare what's different about those columns: their table, their foreign keys, how many distinct values they have

[T6] CHECK with `filter_status`: "Limited by the filters" names the filters that this one is linked to → "linked". Ask only when you could not read the dashboard.

## A. Text or search box instead of a dropdown

Check in this order, and put checks that match a clue or a recent change first:

[A1] CHECK two settings, with `filter_status` for a dashboard filter. First, the filter's own setting: in dashboard edit mode, the filter's settings, under "How should people filter on this column?" (for a SQL variable, "How should users filter on this variable?" in the variables sidebar), and where its values come from. Second, the column's Filtering setting in Table Metadata, on every column the filter is connected to, on every card and every tab. A SQL card can point at a same-named column in a different table, and two tables can share a column name. "Input box" always gives a text box. On a number filter, "Search box" gives a number input with no dropdown list, whatever the values source or the columns. With a custom list as the source, a number input only suggests the values of the list. These two settings come first. When the values come from the connected columns, "Dropdown list" and "Search box" don't decide: the columns do. The filter is a dropdown only when it is connected to a table column, and every connected table column is "A list of all values", and a search box when any column is "Search box". When the values come from a question or a custom list, the filter's own setting decides.
- The filter's own setting is "Input box", or it is "Search box" on a number filter → EXIT-A1-FILTER
- The values come from the connected columns, and `filter_status` says that the filter is connected to no table column (only to custom columns, for example) → EXIT-A1-NO-COLUMN
- The values come from a question or a custom list, and the filter's own setting is "Search box" → EXIT-A1-FILTER
- The values come from the connected columns, and any column is "Search box" or "Plain input box" → EXIT-A1

[A2] If "linked": CHECK whether the parent's current selection leaves any values. Have them clear the parent and look again.
- It works with the parent cleared, and the parent's selection truly has no matching rows → EXIT-A2 (expected)

[A3] If "linked", "mapping" or "users", or the mapping changed recently: CHECK which column the filter is mapped to on each card, with `filter_status` for this filter and for its parent. Look for three things. The filter maps to different columns or tables on different cards; foreign keys to one column, with that column, are the usual setup, and `filter_status` says when they are. Two foreign keys of the same table to one column, such as "created by" and "approved by", are different columns: ask which one the filter is for. A linked child is wired to a column with no foreign key path to the parent's column. The parent isn't wired to all the cards the child is wired to.
- Found → EXIT-A3

[A4] If "linked" (including locked parameters), or only some filters are affected: CHECK the foreign keys on the tables between this filter's column and the linked or locked column: `filter_status` with `field_id` shows the foreign key of one column, and Table Metadata shows the others. A table with two foreign keys that both lead to the locked or parent column, or an unexpected path through a long chain of joins, can leave the lookup with no values or narrow them more than expected.
- Found → EXIT-A4

[A5] If "users" or "embed": CHECK two things. First, where the filter's values come from (the filter's settings, under its selectable values). Second, whether the restricted group can read the table of every column the filter is mapped to. A SQL question as the values source doesn't work for viewers with row or column security. A column on a table the group can't read gives them a search box.
- Found → EXIT-A5

[A7] If "env": CHECK what differs between the two: the Filtering setting (a sync keeps a Filtering setting that someone set by hand, but a database that was added again, or a column that the sync created again after a rename, starts with the default setting), and the database connection, including its name if content was moved with serialization or Remote Sync.

[A8] CHECK cached values: click **Re-scan field** on the field. If that doesn't fix it, **Discard cached field values** on the field, then click **Re-scan field** again (see the gotchas in branch B, also about custom display values). If that doesn't fix it either, or "env" or "embed" points at one database, discard the saved field values for the whole database (Admin, Databases).
- Fixed → EXIT-B2

[A9] CHECK: More than 1,000 distinct values → EXIT-A9 (expected). `filter_status` with `field_id` says when the stored list was cut at its limit.
- Nothing found → EXIT-LOG

## B. Values missing, out of date or wrong

[B1] CHECK with `filter_status`: Where do the filter's values come from? It also says when the source question is in the trash or no longer returns the column.
- A custom list → EXIT-B1. A custom list is fixed and won't follow linked filters or locked parameters.
- A SQL variable → check, in the SQL editor's variables sidebar, that the variable has a values source configured. If not → EXIT-B5.
- Another question or model → first check that the question or model isn't archived and still returns the column chosen for the values. If it doesn't, Metabase uses the connected column instead → B2, and if "linked", also A3 and A4. Else check that the question returns the expected values for this user. It won't follow linked filters or locked parameters either → EXIT-B1.
- The connected column → B2

[B2] CHECK cached values: `filter_status` with `field_id` says when the stored values were updated. If the missing value is newer, or the list looks wrong, click **Re-scan field** on the field. If the list is still wrong, **Discard cached field values** on the field, then click **Re-scan field**. Then, if needed, discard for the whole database.

Gotchas:
- A re-sync doesn't refresh dropdown values.
- A discard also deletes the custom display values of the column (its Display values set to "Custom mapping" in Table Metadata). A re-scan keeps them. A discard for the whole database or a table does that for each of its columns. Before you suggest a discard, ask whether these columns have custom display values, and tell the admin to note them first.
- After a discard, the column has no stored values, and scheduled scans and re-scans of the table or the database skip it. Metabase stores the values again when a filter next asks for the list, or when the admin clicks **Re-scan field** on the column.
- Values for linked filters, locked parameters and users with row-level security are cached separately. The scheduled scan clears them only when the column's full list of values changes, or when they are more than 30 days old. After changes like reassigning which user sees which rows, the full list usually stays the same, so those values can stay stale for up to 30 days unless they're discarded. → EXIT-B6 (expected)
- A value that's new for one tenant but already exists for another doesn't trigger a refresh.

[B3] If "linked", "mapping" or the values don't follow another filter: run A3 and A4. Wiring a child to an extra column with no relationship to the parent mixes unfiltered values into the list.

[B4] CHECK: More than 1,000 distinct values, or long text values? Metabase caches at most 1,000 values and at most about 100,000 characters in total (for example 500 values of 200 characters each). The values that don't fit only turn up by searching. `filter_status` with `field_id` says when the list was cut at its limit. → EXIT-B3

[B5] Is the missing value NULL? NULL is never offered as a dropdown option. → EXIT-B4 (expected)
- Nothing found → EXIT-LOG

## C. Slow dropdown

[C1] CHECK: Is there a database index on the columns the values query uses? For a linked filter, that includes the parent's column. → EXIT-C1

[C2] If a guest or legacy static embed has locked parameters: CHECK how many different columns and tables the locked parameter is mapped to across the cards. The values query has to respect each of them, so each extra table makes the query heavier. → EXIT-C2

[C3] Many distinct values → set Filtering to "Search box". Still slow → EXIT-LOG. Linked filter lookups have had performance fixes in recent versions, so the upgrade question at the end of the general steps matters here.

## D. Can't connect, column missing, or filter disappears

[D1] ASK: Which one is it?
- The filter disappears when they leave edit mode → EXIT-D1
- A column is missing from the list → D2
- It won't connect to one card → D3

[D2] CHECK: The column's Visibility setting, with `filter_status` (`table_id` and `column`). Only "Do not include" hides a column from filters and the query builder. "Only in detail views" hides it only in the table of results, so it is not the cause. If the column comes from a model or a synced copy, also check that its type metadata looks right, for example a text column that only offers "Is empty" and "Not empty". → EXIT-D2

[D3] ASK: What kind of column or card is it?
- A time grouping filter, and the card has a custom column added after Summarize → EXIT-D3 (expected)
- The filter type doesn't match the column or variable type. Examples: a text filter on a true/false custom column, or a SQL variable whose type doesn't match the filter. → EXIT-D4
- A linked filter on a custom column or a summary → EXIT-D5 (expected)
- A card that combines several questions → connect each one by hand

[D6] CHECK yourself before you ask: `filter_status` with `dashboard_id` and `filter` lists the cards that the filter is connected to, with the column on each, and the cards that it is not connected to.
- The card that the filter doesn't change is not connected → EXIT-D6
- It is connected → look at the column that the filter uses on that card, and run A3. If the mapping looks right → E1

## E. Errors and wrong results

[E1] CHECK: Call `read_logs` with words of the exact error text. If that does not explain it, search the docs for the error text with `search_docs`, and read the section that fits with `read_doc`. Then:
- Typed dates are read in the wrong order (day and month swapped) → EXIT-E3
- The numbers look wrong → compare the SQL Metabase generates in the working and failing cases. For example, changing the time grouping recalculates ratios over the whole period, which is expected.
- Filters aren't passed when someone clicks through from a dashboard in an SDK embed → EXIT-ESC

## Exits

- EXIT-A1-FILTER: In the filter's settings, choose "Dropdown list" and save the dashboard (or the question, for a SQL variable). Changing the column's setting in Table Metadata or re-scanning doesn't change "Input box", or "Search box" on a number filter. When the values come from the connected columns, also check the columns as in EXIT-A1: a column set to "Search box" still gives no dropdown.
- EXIT-A1-NO-COLUMN: Connect the filter to a table column, or choose "Dropdown list" with a custom list or another question as the values source. A linked filter can't use these two sources. In an embed where a locked parameter limits rows, read EXIT-B1 first: these two sources show every viewer the same values. A re-scan doesn't help.
- EXIT-A1: Set Filtering to "A list of all values" on each column that's set to something else, then click **Re-scan field** on each of them.
- EXIT-A2: Expected. A linked filter falls back to a text box when the parent selection leaves no values.
- EXIT-A3: Map the filter to the same column on every card. Wire the parent to every card the child uses, or unwire the child from columns with no relationship to the parent.
- EXIT-A4: Remove or correct the extra foreign key in Table Metadata so there's one clear path. If the locked parameter limits which rows a viewer sees (for example a customer or tenant ID), never suggest unlocking it: that shows every viewer the rows of all the others. Then fix the foreign keys, or map the locked parameter to fewer different columns (EXIT-C2). Only a locked parameter that hides no data can be made editable instead.
- EXIT-A5: Use a query builder question, or the column itself, as the values source, and map the filter to a column the restricted group can read.
- EXIT-A9: Expected above 1,000 distinct values. "Search box" is the recommended setting.
- EXIT-B1: Switch the values source to the connected column if it needs to follow other filters or locked parameters. In an embed where a locked parameter limits rows, a custom list or a question as the source shows every viewer the same values. The connected column hides the other viewers' values only when both the filter and the locked parameter are mapped to table columns on the cards. If a card's column is a custom column or a column of a SQL question's results, Metabase gets the values by running the card, and the locked parameter doesn't narrow them. That is only when every card maps the filter to such a column. When some cards map it to a table column and others to such a column, the values come only from the table columns: values that only the custom or SQL column has are missing from the dropdown, and a locked parameter mapped only to such a column doesn't narrow them. Then map the filter and the locked parameter to a table column on every card, or set the filter to "Input box" if the values themselves must stay hidden. After the change, preview the embed with the value of one customer or tenant and check that the dropdown shows only their values.
- EXIT-B2: Done. If it keeps happening, check the scan schedule.
- EXIT-B3: Set Filtering to "Search box", or connect the filter to a column with fewer values.
- EXIT-B4: Expected. Workaround: a custom column that replaces NULL with a label like "Empty".
- EXIT-B5: Set up the variable's dropdown values in the variables sidebar (see the SQL parameters page).
- EXIT-B6: Expected. Discard cached field values on the table whenever the assignments change. This can be scripted with the API. The discard also deletes custom display values (see the gotchas in branch B).
- EXIT-C1: Add an index on the columns the values query uses. Their database admin does this.
- EXIT-C2: Keep the locked parameter connected to every card it filters now. A card that loses its mapping is no longer limited by it, and shows every viewer the rows of all the others. To make the lookup lighter, map it on each card to the same column, reached the same way, for example the customer or tenant ID column of one table that every card starts from. The same column reached through a different join on some cards still makes the lookup check each path. After the change, preview the embed with the value of one customer or tenant, and check that every card shows only their rows.
- EXIT-D1: Expected. A filter that isn't connected to any card on the current tab isn't shown. Connect it to a card.
- EXIT-D2: If Visibility is "Do not include", set it to "Everywhere". If the type metadata is wrong, fix the column's type, or refresh the model's metadata where it was created.
- EXIT-D3: Expected. Workarounds: move the calculation into Summarize, move it before Summarize, or use SQL with a time grouping variable.
- EXIT-D4: Match the filter type to the column or variable type, for example a Boolean filter for a true/false column.
- EXIT-D5: Expected. Link on a database column instead, or create the column in the database or in a view.
- EXIT-D6: The filter isn't connected to that card. In dashboard edit mode, click the filter and pick a column on that card. If the card offers no column for the filter → D3.
- EXIT-E1: Too much filter state in the request. Self-hosted: increase MB_JETTY_REQUEST_HEADER_SIZE (default 8192), plus any limit on a proxy in front of Metabase. Metabase Cloud: support can raise it. Meanwhile, select fewer values or split the dashboard into tabs.
- EXIT-E2: A known bug in some version 63 releases when filtering a text column for "true" or "false". If it happens on this instance's version, treat it as a bug. Workaround: a SQL question.
- EXIT-E3: Pick the date from the calendar, or type it as YYYY-MM-DD.
- EXIT-LOG: The cause is still unknown. Only if "linked" (a linked filter, or locked parameters in a guest or legacy static embed), the linked filter logs can help; they don't help with a filter that isn't linked, so skip them otherwise. Have the admin load the "Linked filters troubleshooting" preset on the Log levels page (its path is in the `read_logs` output) for a limited time. Then ask them to open the dashboard in a new browser tab and use the filter, keeping this chat open, and to tell you when they've done it. Read the lines yourself with `read_logs`, the namespace `metabase.parameters.chain-filter` and level `debug` (these lines are debug, not warnings). "Could not choose between multiple FKs for a chain filters join" means two foreign key paths lead to the linked column: go to the foreign key check (A4). If nothing shows up, say so: no log line does not rule out a foreign key problem, so still do the foreign key check (A4) if it hasn't been done.
  Then go to the end of the general troubleshooting steps.
- EXIT-ESC: Likely a bug. Go to the end of the general troubleshooting steps.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/filters.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/linked-filters.html
- https://www.metabase.com/docs/latest/embedding/parameters.html
