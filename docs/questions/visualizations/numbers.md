---
title: Numbers
summary: Display a single number nice and big, with formatting options and conditional colors.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/numbers
---

# Numbers

The **Numbers** option is for displaying a single number, nice and big.

![Number](../images/number.png)

If you want to display the change in the number from period to period, you can use the [Trend chart](../visualizations/trend.md) instead.

## Create a number chart

To create a number chart, you need a query that returns a single record with at least one number in it, like "Count of orders".

1. Build a query that returns at least one number. You can build it either in the [query builder](../query-builder/editor.md) or in the [native query editor](../native-editor/writing-sql.md).

   ![Number query](../images/number-query.png)

2. Run the query:

   - If you're in the query builder, click **Visualize**;
   - If you're in the native editor, click **Run query**.

3. If the "Number" visualization has not already been applied by default, change the visualization type by clicking **Visualization** in the bottom left and selecting "Number" from the sidebar.

   ![Number type](../images/number-type.png)

4. If your query returns multiple values, you might need to manually select which value to display as the big number. Open visualization settings by clicking on the **gear** button in the bottom left, and select the **Field to show** in the **Formatting** settings.

## Number chart settings

To open the chart settings, click on the **Gear** icon at the bottom left of the screen.

### Formatting options

In the **Formatting** tab, you can add a prefix or suffix, set the number of decimal places, multiply the number (for example, to convert units), and more. See [Formatting values on a chart](./visualization-settings/formatting.md#number-formatting-options).

![Number format](../images/number-format.png)

### Conditional colors

To change the color of the displayed number based on the value, go to the **Conditional colors** tab option in chart settings. Add the intervals and the corresponding colors (for example, make the number red if the value is less than 50, and green if it's more than 50). You can leave the lower and/or upper bounds empty.

![Number color](../images/number-colors.png)
