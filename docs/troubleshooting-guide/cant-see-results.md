---
title: Someone can't see a question's results
summary: Figure out why someone can't see the results of a question or dashboard card, and which collection or data permissions to change.
---

# Someone can't see a question's results

If someone sees "Sorry, you don't have permission to see this card" on a dashboard, or can open a question but can't see its results, an admin can use this guide to find out which permission is missing.

To see a question's results, people need access to:

- The [collection](../permissions/collections.md) where the question is saved.
- The collections of any other questions or models that the question is built on.
- The [data](../permissions/data.md) that the question queries.

Access to a dashboard doesn't include access to all of its cards, because a dashboard can include questions saved in other collections.

If the person can see results, but some rows or columns are missing, see [Troubleshooting row and column security](./row-and-column-security.md) instead.


## Check the groups the person is in

Before you start, go to **Admin** > **People** and note which groups the person is in. Everyone is also in the All Users group. If a person's groups have different permissions, the person gets the most permissive access.

On Pro and Enterprise plans, you can use the [dependency graph](../data-modeling/tools/graph.md) to see all of the questions, models, and tables that a question is built on, instead of opening them one by one in steps 2 and 3.

## 1. Check the question's collection

Check that the person can access the collection where the question is saved. If the problem is on a dashboard, click the title of the card to open the question and see where it's saved. Moving a dashboard to another collection doesn't move questions that are saved in other collections.

If the person can open the question itself, they have access to its collection, so you can go to the next step.

If the person doesn't have access to the collection, you can either:

- Give one of the person's groups **View** access to the collection. See [Setting permissions for collections](../permissions/collections.md#setting-permissions-for-collections).
- Move the question to a collection that the person can access.

If the question is in someone's [personal collection](../permissions/collections.md#personal-collections), you'll need to move the question, because you can't change the permissions on a personal collection.

## 2. If the question uses SQL, check for any blocked tables in the database

{% include plans-blockquote.html feature="Blocked view data permission" %}

If you're not on a Pro or Enterprise plan, you can skip this step.

1. Check whether the question is a SQL question. If it's a query builder question, check whether any of the questions or models that it's built on use SQL. You may need to go back through several questions.
2. If there's SQL anywhere in the chain, go to **Admin** > **Permissions** > **Data** and select one of the person's groups.
3. Check whether **View data** is set to **Blocked** for _any_ table in the database, including tables that the SQL query doesn't use.
4. Repeat for the person's other groups. A table is only blocked for the person if none of their groups can view it.

Metabase doesn't parse SQL to find out which tables a query uses. If even one table in the database is blocked for a person, they can't see the results of any SQL question that queries that database. See [Blocked view data permission](../permissions/data.md#blocked-view-data-permission).

To fix the problem, you can either:

- Change **View data** to **Can view** for all of the blocked tables in the database. The group will be able to see the data in those tables, so check that they're allowed to.
- Rebuild the SQL question in the query builder, using only tables that the person can view.

## 3. Check every source table and question

If the problem isn't the question's collection or a SQL query, check everything that the question is built on.

1. Open the question in the editor and note its data source, as well as any tables, questions, or models that it joins.
2. If a source is another question or model, open that one and note its sources too. Repeat until you get to the tables.
3. For each source question or model, check that one of the person's groups has at least **View** access to the collection where it's saved. For example, if question B is built on question A, people need access to the collections of both questions to see the results of question B.
4. For each table, go to **Admin** > **Permissions** > **Data** and check whether **View data** is set to **Blocked** in all of the person's groups. Blocked is only available on Pro and Enterprise plans.

If the person is missing access to a source question or model, give one of their groups access to its collection, or move it to a collection that the person can access. If a table is blocked, change **View data** to **Can view** for one of the person's groups, or change the question to use a different table.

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
