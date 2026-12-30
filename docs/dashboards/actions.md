---
title: Actions on dashboards
summary: Add buttons to a dashboard that create, update, or delete records, and connect them to dashboard filters.
---

# Actions on dashboards

![Dashboard with filter, action button, and detail card view](https://cdn.metabase.com/docs/ae5cf9fbc5eff3060b0ebc96e98eb04b1dbc1ce1025aae22a1bcdbc746d12d83/dashboard-filter-action.png)

## Create an action

To add an action button to a dashboard, an admin first needs to create a [data action](../data-modeling/data-actions.md#create-a-data-action) or a [model action](../data-modeling/models/actions/introduction.md). We recommend data actions, since Metabase is gradually phasing out model actions.

## Add an action button to a dashboard

Once you've [created an action](#create-an-action), you can add a button to a dashboard to perform that action:

1. Visit a dashboard page and click the **pencil** icon to start editing the dashboard.
2. Click on the **box with a mouse pointer** to add an action.

   Metabase will add an action button to the dashboard grid, and open a sidebar with button settings:

   - **Button text**: A label explaining what the button does, e.g., "Add record".
   - **Button variant**: How a button looks. You can select from a variety of handsome buttons:

     ![Button types](https://cdn.metabase.com/docs/70dcd4a31bf2af5e32b76534584c0c54cf42768c7cbaf9f2f6bf49ed02e2a548/buttons.png)

3. Pick an action to connect to the button. The list shows the actions of each model, and the data actions under **Data actions**.
4. For every field in the action, select whether people should supply the value themselves, or whether the action should use the value from the dashboard filter. See [Connecting an action to a dashboard filter](#connect-an-action-to-a-dashboard-filter).
5. Click **Done**, and **Save** the dashboard.

People viewing the dashboard will be able to click the button and perform your chosen action:

![Button form](https://cdn.metabase.com/docs/066cb14380a727cd52759959f18834d04f2cae21a131cdc3197dc7d04b564087/button-form.png)

You can add as many buttons as you want, and wire them up to one or more filters.

## Connect an action to a dashboard filter

When people click the action button on a dashboard, they'll be prompted to input values in the fields defined by that action. Alternatively, you can pre-fill some action fields with the values selected for a dashboard filter. Passing filter values to action fields is useful when the dashboard filters by an ID, and you want the action button to update the record associated with that ID.

To connect an action field to a filter on a dashboard:

1. On a dashboard with an action button, click the **pencil icon** to edit the dashboard.
2. [Add a filter](./filters.md) to a dashboard, connect the filter to one or more cards, and click **Done** in the bottom of the sidebar.
3. [Add an action button to the dashboard](#add-an-action-button-to-a-dashboard) (if you haven't already).
4. Hover over the action button and click on the **gear** icon, and select **Change action**.
5. Click the field's dropdown to select where the action should get its value, and pick a filter to connect to (filters will be referenced in the dropdown by their name):

   ![Wiring up an action button to a dashboard filter](https://cdn.metabase.com/docs/d2c04d4d207fc47e5e1238674797ec8ac5114f9ebc1d6b8ecc7e03265facbec0/id-value.png)

## Actions are unavailable for public dashboards and dashboards in guest embeds

While you can add actions to dashboards and use them in your Metabase, actions won't work on dashboards accessed via [public links](./introduction.md#sharing-dashboards-with-public-links), or dashboards in guest embeds.

If you want people outside of your Metabase to use an action, you can share a [data action as a public form](../data-modeling/data-actions.md#share-a-data-action-as-a-public-form), or expose actions via [modular embedding](../embedding/modular-embedding.md) with SSO or [full app embedding](../embedding/full-app-embedding.md).

## Further reading

- [Model actions](../data-modeling/models/actions/start.md)
- [Editable tables](../databases/editable-tables.md)
