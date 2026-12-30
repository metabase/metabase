---
title: Data actions
summary: Data actions insert, update, or delete rows in your database. You can run them in Data Studio, on dashboard buttons, or as public forms.
redirect_from:
  - /docs/latest/actions
  - /docs/latest/actions/start
---

# Data actions

![A table action that inserts a row into the Products table](https://cdn.metabase.com/docs/a058c0160ef0c8afad33f15ed25f061ab655129aa2f3e5e889c4e9207e0ec720/add-product-data-action.png)

_Data Studio > Data actions_

Data actions let people change the data in your database. For example, a data action can add a product, update a customer's address, or mark an order as refunded.

Each data action does one job: it inserts, updates, or deletes rows. An admin sets up the action once, and people can only make the changes that the action allows.

You can run data actions in three ways:

- **In Data Studio**, to test an action or make a one-off change. See [Run a data action](#run-a-data-action).
- **As a public form**, to collect data from people outside Metabase, like event sign-ups or feedback. See [Share a data action as a public form](#share-a-data-action-as-a-public-form).
- **As a button on a dashboard**. See [Actions on dashboards](../dashboards/actions.md).

Unlike [model actions](./models/actions/introduction.md), data actions don't belong to a [model](./models/models.md). Metabase is gradually phasing out model actions in favor of data actions. To move your model actions, see [Convert model actions to data actions](#convert-model-actions-to-data-actions).

If you [sync the Library](./semantic-layer/library.md#versioning-the-library) with [Git integration](semantic-layer/git-integration.md), your data actions sync with it.

## Databases that support data actions

Data actions are available for the following databases:

- [PostgreSQL](../databases/connections/postgresql.md)
- [MySQL](../databases/connections/mysql.md)

The same databases support [model actions](./models/actions/introduction.md) and actions in [data apps](../data-apps/build.md#what-a-data-app-can-read-and-write).

You can't turn on data actions for a database that uses [database routing](../databases/database-routing.md).

## Turn on data actions for a database

_Admin > Databases > Data actions_

Before you can create or run actions on a database, an admin has to turn on data actions for that database. The setting covers every kind of action on the database: data actions, actions in [data apps](../data-apps/build.md#what-a-data-app-can-read-and-write), and [model actions](./models/actions/introduction.md).

You can turn on data actions only for [databases that support them](#databases-that-support-data-actions).

1. Click the **grid** icon in the upper right, and go to **Admin** > **Databases**.
2. Click the database.
3. In the **Data actions** section, turn on **Data actions**.

Actions write to your database, so the database user you use to connect to the database needs [write privileges](../databases/users-roles-privileges.md#privileges-to-enable-actions-and-editable-table-data). If the database has a [writable connection](../databases/writable-connection.md), actions use it.

## Create a data action

Only admins can create data actions. The **New** button only shows up if an admin has [turned on data actions](#turn-on-data-actions-for-a-database) for at least one database.

You can create a data action in two ways:

- **[Write SQL](#create-a-data-action-with-sql)** for changes that need your own logic, like updating every order for a customer.
- **[Pick a table](#create-a-data-action-that-changes-one-row)** for an action that adds, updates, or deletes one row.

### Create a data action with SQL

1. Go to [Data Studio](./data-studio.md#get-to-data-studio) > **Data actions**.
2. Click **New** > **SQL query**.
3. Write your SQL. Each `{% raw %}{{ variable }}{% endraw %}` in the SQL becomes a field on the action's form. For examples, see [Example custom actions](./models/actions/custom.md#example-custom-actions).
4. Click **Save**, enter a **Name**, pick a **Folder**, and click **Save** again.

### Create a data action that changes one row

Pick a table and an operation, and Metabase builds the form from the table's columns. The table must have exactly one primary key.

1. Go to [Data Studio](./data-studio.md#get-to-data-studio) > **Data actions**.
2. Click **New** > **Table**, and pick a table. The picker only lists tables in databases with data actions turned on.
3. Under **Operation**, pick **Insert** to add a row, **Update** to change a row, or **Delete** to remove a row. Update and Delete find the row by its primary key, and Update keeps the current value of any field you leave empty.
4. Click **Save**, enter a **Name**, pick a **Folder**, and click **Save** again.

## Run a data action

1. Go to **Data Studio** > **Data actions** and click the action.
2. Go to the **Run** tab and click the **Run** button.
3. Fill out the form and submit it. Metabase makes the change in your database.

If the **Run** button is grayed out, [data actions are turned off](#turn-on-data-actions-for-a-database) for the action's database, or you don't have access to that database.

![The form for the Add product action](https://cdn.metabase.com/docs/0667e2ce61d33c3ed005612a014f653f6a01124c9738d18aeaf5ea171ecd1de8/data-action-form.png)

## Edit a data action

Go to **Data Studio** > **Data actions** and click the action.

- **To change what the action does**, go to the **Definition** tab. For a SQL action, click **Edit definition**. For a table action, click **Change table** or pick another **Operation**.
- **To change the action's form**, go to the **Fields** tab and click a field to change its type, input, default value, and more. A SQL action has one field for each `{% raw %}{{ variable }}{% endraw %}` in the SQL. A table action has one field for each column that it writes (for Delete, only the primary key), and you can only show or hide these fields. If you turn off **Show field**, the action uses the field's default value.

![The Fields tab of the Add review action, with the details of the Rating field](https://cdn.metabase.com/docs/f764c875180d2ff38cb6c0ed65c0cbde6d2bb57799c82a310536617106e15b39/data-action-fields.png)

## Share a data action as a public form

A public form lets anyone with the link run the action without signing in to Metabase.

1. Open the action and go to the **Settings** tab.
2. Turn on **Make public**, and copy the **Public link**.
3. Optional: Enter a **Success message** that people see after they submit the form.

Only admins can make an action public, and [public sharing](../embedding/public-links.md) must be on.

Public forms don't check [row and column security](../permissions/row-and-column-security.md#people-with-row-and-column-security-cant-run-actions). Anyone with the link can run the action, even on a database where row and column security applies to some groups.

## Check what uses a data action before you change it

{% include plans-blockquote.html feature="Dependency graph" %}

Open the action and go to the **Dependencies** tab to see the action's [dependency graph](./tools/graph.md).

## Use folders to control who can run data actions

Anyone who can view a folder can run the actions in it. So use folders to give each group the actions it needs. For example, put the actions that your support team uses in a "Support" folder, and give only the Support group view access to that folder.

- **Create a folder**: Click **New** > **Collection**.
- **Change who can run a folder's actions**: Click the **three-dot** menu next to the folder, and select **Change permissions**. For actions that aren't in a folder, click the **three-dot** menu next to the **New** button, and select **Change permissions**.
- **Move an action to another folder**: Open the action, click the **three-dot** menu next to its name, and select **Move**.

![The permissions of the Reviews folder, where only the Data Analysts group can view the folder's actions](https://cdn.metabase.com/docs/565c92fac5f2453c7da81c42ac8a87d7ff1d8320e1cbe2ee619053437f245849/data-action-folder-permissions.png)

## Archive and unarchive data actions

- **Archive an action**: Open the action, click the **three-dot** menu next to its name, and select **Archive**. Public forms that use an archived action stop working until you unarchive the action.
- **Archive a folder**: Click the **three-dot** menu next to the folder, and select **Archive**. Metabase archives the folder's actions with it.
- **Unarchive an action or folder**: Click the **three-dot** menu next to the **New** button, select **View archived actions**, and click the **Unarchive action** or **Unarchive folder** icon. Unarchiving a folder brings back the actions that Metabase archived with it, but not actions that someone archived on their own.

## Convert model actions to data actions

Admins can convert a [model action](./models/actions/introduction.md) to a data action. Metabase moves the action out of its model and into the data actions folder you pick.

1. Go to **Data Studio** > **Data actions**.
2. Click the **three-dot** menu next to the **New** button, and select **Migrate model actions**.
3. In the list of model actions, click the action you want to convert.
4. In the sidebar, click **Convert to a data action**.
5. In the modal, pick a **Folder to save this action in**, and click **Convert to a data action**.

After the conversion:

- Dashboard buttons that use the action keep working. Like any data action, only people who can view the action's folder and have access to the action's database can run it.
- Metabase removes each button's filter connections to fields that aren't in the converted action.
- If the action is public, its public link keeps working.

You can't convert a [basic action](./models/actions/basic.md) whose model isn't based on a table.

## Data action permissions

Anyone who can view a data action's folder and has access to the action's database can run the action. To run an action in Data Studio, people also need [access to Data Studio](./data-studio.md#permissions-for-data-studio). People without access to Data Studio can run an action through a [public form](#share-a-data-action-as-a-public-form).

Only admins can create, edit, move, archive, or unarchive data actions and their folders. You can't give other groups [Curate access](../permissions/collections.md#collection-permission-levels) to data actions folders.

## Further reading

- [Data Studio](./data-studio.md)
- [Data apps](../data-apps/start.md)
- [Data tests](./tools/tests.md)
- [Introduction to model actions](./models/actions/introduction.md)
- [Basic actions](./models/actions/basic.md)
- [Custom actions](./models/actions/custom.md)
