---
title: Editable tables
summary: Admins can create, update, and delete data in tables right in Metabase.
redirect_from:
  - /docs/latest/data-modeling/editable-tables
---

# Editable tables

{% include plans-blockquote.html feature="Editable tables"  %}

Admins can enable editable tables in Metabase, which will allow admins to edit data in tables directly from Metabase.

![Add option](https://cdn.metabase.com/docs/32ccf48f870b5703be68a3b917015c66383dc79f16f29c1af2aea07610ec02b3/add-option.png)

## Databases that support editable tables

Currently, editable tables are available for the following databases:

- PostgreSQL
- MySQL

## Setting up editable tables

_Admin > Databases > Editable tables_

To set up table editing, admins can:

1. Click the **grid** icon in the top right.
2. Select **Admin**.
3. Click **Databases**.
4. Select your database.
5. Toggle on **Editable table data**.

For this to work, Metabase's connection to your database must support writing back to its tables. See [privileges to enable actions and editable table data](./users-roles-privileges.md#privileges-to-enable-actions-and-editable-table-data).

## Update or delete records in a table

_Browse Databases > Edit table_

To update or delete records in a table:

1. Open the left sidebar.
2. In the Data section, click **Databases**.
3. Hover over the table you want to edit and click the **Pencil** icon.

   ![Edit table](https://cdn.metabase.com/docs/918166117365282f7bd488e503dc62bc5ee0b488f81bb9c67f79945439342dee/edit-table.png)

4. Edit rows in the table just like you would in a spreadsheet.

Depending on the data in the column, Metabase may show a list of values to choose from. If you need to add an option to that list, simply type out the option and add it (you may need to refresh the browser for the new option to show up in the list).

![Add option](https://cdn.metabase.com/docs/32ccf48f870b5703be68a3b917015c66383dc79f16f29c1af2aea07610ec02b3/add-option.png)

To remove an option from the list of values, you'll need to change any records with that value to a different value.

## Create a new record

![Create new record](https://cdn.metabase.com/docs/d5f8d8ca063098fbc6652c82307fab646c730d0e12cd82670289b4918f95f6cd/create-new-record.png)

You can add a row to a table by clicking **+ New record** in the top right of the table. Fill out the fields. Metabase will respect field constraints, so if a field is required, Metabase will prevent you from saving the record until you fill in the required field.

## Delete a record

To delete a record, check the box next to the record you want to delete and click **Delete**. Deletion is permanent. Metabase will prompt you to confirm the deletion.

You can also select multiple rows and delete them all at once (nervous sweating).

If you try to delete a row that has foreign key references from other tables, your database may prevent the deletion to maintain referential integrity. You'll see an error message like "Other rows refer to this row so it cannot be deleted." To delete these rows, you'll either need to remove the referencing rows first, or change the foreign key constraints in your database.

## Metabase enforces type constraints

- You can't edit sequential primary keys.
- If you try to add a value of a different type (like changing the number 13579 to the string "Wizard"), Metabase won't allow it.

## Editable table data vs. actions

Metabase offers two ways to modify data in your database: **editable table data** and [actions](../data-modeling/data-actions.md).

### When to use editable tables

Use editable table data to:

- Do data maintenance or cleanup.
- Modify many records at once.
- Get direct access to all table data.
- Do one-off data corrections.

You need to be an admin to edit tables directly.

### When to use actions

Use actions to:

- Create custom forms.
- Give non-admins the ability to modify data.
- Add a button to a dashboard to trigger a form or query.

See [data actions](../data-modeling/data-actions.md), or [model actions](../data-modeling/models/actions/introduction.md) for dashboard buttons.
