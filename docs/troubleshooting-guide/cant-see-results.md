---
title: Someone can't see a question's results
summary: Find out which permission is stopping someone from seeing a question or dashboard card, starting with whether they can open the question itself.
---

# Someone can't see a question's results

If someone sees "Sorry, you don't have permission to see this card" on a dashboard, or can open a question but can't see its results, an admin can use this guide to find out which permission is missing.

To see a question's results, people need access to:

- The [collection](../permissions/collections.md) where the question is saved.
- The collections of any other questions or models that the question is built on.
- The [data](../permissions/data.md) that the question queries.

Access to a dashboard doesn't include access to all of its cards, because a dashboard can include questions saved in other collections.

If the person can see results, but some rows or columns are missing, see [Troubleshooting row and column security](./row-and-column-security.md) instead.

## Check whether the person can open the question

1. Go to **Admin** > **People** and note which groups the person is in. Everyone is also in the All Users group. If a person's groups have different permissions, the person gets the most permissive access.
2. If the problem is on a dashboard, click the title of the card to open the question.
3. Send the person a link to the question, and ask them to open it.

If the person can't open the question, [check the question's collection](#the-person-cant-open-the-question). If they can open the question but can't see the results, [check what the question is built on](#the-person-can-open-the-question-but-cant-see-results).

## The person can't open the question

The person doesn't have access to the collection where the question is saved. You can either:

- Give one of the person's groups **View** access to the collection. See [Setting permissions for collections](../permissions/collections.md#setting-permissions-for-collections).
- Move the question to a collection that the person can access.

If the question is in someone's [personal collection](../permissions/collections.md#personal-collections), you'll need to move the question, because you can't change the permissions on a personal collection.

Moving a dashboard to another collection doesn't move questions that are saved in other collections.

## The person can open the question, but can't see results

The person is missing access to something that the question is built on.

### Find the question's sources

1. Open the question in the editor and note its data source, as well as any tables, questions, or models that it joins.
2. If a source is another question or model, open that one and note its sources too. Repeat until you get to tables or a SQL query.

On Pro and Enterprise plans, you can use the [dependency graph](../data-modeling/tools/graph.md) to see all of a question's sources in one place.

Once you have the list of sources, check each of the following.

### Check the collections of source questions and models

Check that one of the person's groups has at least **View** access to the collection of every question and model on your list. For example, if question B is built on question A, people need access to the collections of both questions to see the results of question B.

If the person is missing access to a collection, give one of their groups access, or move the source question or model to a collection that the person can access.

### Check for blocked tables

{% include plans-blockquote.html feature="Blocked view data permission" %}

If you're not on a Pro or Enterprise plan, you can skip this check.

1. Go to **Admin** > **Permissions** > **Data** and select one of the person's groups.
2. Check the group's **View data** permission for every table on your list.
3. Repeat for the person's other groups.

If a table is **Blocked** in all of the person's groups, change **View data** to **Can view** for one of the groups, or change the question to use a different table.

### If there's a SQL query, check every table in the database

If the question, or any question or model that it's built on, uses SQL, check the **View data** permission for _every_ table in the database, including tables that the query doesn't use.

Metabase doesn't parse SQL to find out which tables a query uses. If even one table in the database is blocked for a person, they can't see the results of any SQL question that queries that database. See [Blocked view data permission](../permissions/data.md#blocked-view-data-permission).

To fix the problem, you can either:

- Change **View data** to **Can view** for all of the blocked tables in the database. The group will be able to see the data in those tables, so check that they're allowed to.
- Rebuild the SQL question in the query builder, using only tables that the person can view.

## Check that the problem is fixed

Ask the person to reload the question or dashboard, or [check their access yourself](./data-permissions.md#checking-someones-access-to-a-table-or-schema).

## Related problems

- [My permissions aren't working](./permissions.md).
- [I can't view or edit my question or dashboard](./cant-view-or-edit.md).
- [A user group has the wrong access to a table or schema](./data-permissions.md#a-user-group-has-the-wrong-access-to-a-table-or-schema).

## Are you still stuck?

If you can’t solve your problem using the troubleshooting guides:

- Search or ask the [Metabase community](https://discourse.metabase.com/).
- Search for [known bugs or limitations](./known-issues.md).
