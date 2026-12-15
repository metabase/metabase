---
title: Custom actions
summary: Write your own SQL to update records in your database, then run it from a form, a dashboard button, or a public link.
redirect_from:
  - /docs/latest/actions/custom
---

# Custom actions

![Custom action](https://cdn.metabase.com/docs/315aae593f01c56124664cfd5bd63786a23091a60bbbf2ddf58a7da992594794/custom-action.png?w=2394&h=838)

## Creating a custom action

Only admins can create custom actions.

1. First, [create a model](../../../data-modeling/models/models.md).
2. Visit the model and click the **info** button.
3. Click **Actions**.
4. Click **New action**.

To write an action without a model, see [Data actions](../../data-actions.md).

In the action editor, you can write your own code to create an action, like writing an action that would only update a subset of the columns in a table. See [Example actions](#example-custom-actions).

## Field types for action variables

For each {% raw %}{{ variable }}{% endraw %} that you set in an action, you'll need to set the field type.

Each of these variable field types presents different options. Click on the gear icon to change options.

If you don't require a variable, you can optionally specify a default value for Metabase to use in cases where people don't fill out the field. In the SQL code, remember to enclose any optional variables and commas in brackets, like `{% raw %}[[, column = {{ optional_variable }}]] {% endraw %}`.

You can include placeholder text for all fields in the action form.

**Text**

- Text
- Long text
- Dropdown
- Inline select

**Number**

- Number
- Dropdown
- Inline select

**Date**

- Date
- Date + Time

For both **Dropdown** and **Inline select**, you can specify a list of options to present on the form, with each option on its own line.

![Dropdown select](https://cdn.metabase.com/docs/d16463c4eb57f194476507f60f763029d88d8b741bb0fa3f7c6d758bebd1d97b/dropdown.png?w=2546&h=1682)

## Appearance

The appearance tab in the action editor modal will display a preview of the variable's form element. In the image below, we've clicked on the variable's **gear** and set the variable to use a text > dropdown list. The appearance section gives a preview for what the form element would look like:

![Appearance gives a preview of the form element](https://cdn.metabase.com/docs/13915a292bc6b29691b956966bab1001f6e77afc58d404c6cf5864722bf5e94e/appearance.png?w=1684&h=1050)

## Action settings

To change an action's settings, open the action and click the **gear** icon (**Action settings**).

### Make public

Creates a publicly shareable link to the action form. Anyone with access to that link can fill out the form and run the action. Useful for creating surveys.

Only admins can make an action public, and [public sharing](../../../embedding/public-links.md) must be on.

![Public action form](https://cdn.metabase.com/docs/f0d1a980d5c3fbff22ba84b56112c2f4abf27c839c3e1b62701275c1a2aa7ffa/public-form.png?w=1646&h=1424)

### Set a success message

Here you can edit the success message, which is the message Metabase will display in the toast that pops up after Metabase hears back from the database that everything went smoothly.

If something goes wrong, Metabase will display the error message it received from the database.

## Deleting a custom action

Only admins can delete a custom action. Deleting it also removes any dashboard buttons and public forms that use it. Moving the model to the trash also deletes its actions; see [Deleting a model deletes its actions](./introduction.md#deleting-a-model-deletes-its-actions).

1. Visit the model, click the **info** button, and click **Actions**.
2. Click the **...** next to the action, and select **Delete**.
3. Confirm by clicking **Delete**.

## Example custom actions

### Example `UPDATE` action

You could write an action that would update the `plan` column for a record in the `invoices` table:

```sql
{% raw %}
UPDATE invoices
SET plan = {{ plan }}
   [[, payment = {{ payment }}]]
WHERE
   id = {{ id }}
{% endraw %}
```

The above code will create a form that prompts people to input updated values for the (required) `plan` field and optionally the `payment` field for a given record specified by `ID`.

The code in brackets `[[ ]]` makes the statement optional: the bracket-enclosed statement will only run if someone inserts a value in the payment field. Note the comma that separates the statements is _inside_ the brackets.

![Example action form](https://cdn.metabase.com/docs/ec0722564ceb708729541e82c998ff3e5d4be0bd5d1c37f930e119d0e17a795b/form.png?w=1780&h=880)

### Example `INSERT` action

Insert statements are pretty straightforward:

```sql
{% raw %}
INSERT INTO invoices (
  account_id
  ,payment
  ,expected_invoice
  ,plan
  ,date_received
)
VALUES (
  {{ account_id }}
  ,{{ payment }}
  ,CAST ({{expected_invoice}} AS boolean)
  ,{{plan}}
  ,({{date_received}}
);
{% endraw %}
```

### Casting field values in actions

If you get a type error when you submit a form, you may need to `CAST` the data type in the query so it matches the data type of the target field in the database. Here we're casting a value to a `boolean`:

```sql
{% raw %}
UPDATE invoices
SET expected_invoice = CAST({{expected_invoice}} AS boolean)
WHERE id = {{id}};
{% endraw %}
```

### Referencing saved questions in actions

You can also reference saved questions in actions. Here we're taking the results of a `SELECT` statement on a saved question ("Potential customers") and inserting the results into a `people_to_write` table.

```sql
{% raw %}
WITH prospects AS {{#6-potential-customers}}

INSERT INTO
  people_to_write (
  first_name
  ,last_name
  ,email
  )
SELECT
  first_name
  ,last_name
  ,email
FROM prospects;
{% endraw %}
```

## Further reading

- [Introduction to model actions](./introduction.md)
- [Basic actions](./basic.md)
- [Actions in dashboards](../../../dashboards/actions.md)
