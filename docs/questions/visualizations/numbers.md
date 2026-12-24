---
title: Numbers
summary: Display a single number nice and big, with formatting options and conditional colors.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/numbers
---

# Numbers

The **Numbers** option is for displaying a single number, nice and big.

![Number](https://cdn.metabase.com/docs/52b9c924d53ef4830250d323d6ad1698fd4112c5eaf968bf9f3001cef21e0547/number.png)

If you want to display the change in the number from period to period, you can use the [Trend chart](../visualizations/trend.md) instead.

## Create a number chart

To create a number chart, you need a query that returns a single record with at least one number in it, like "Count of orders".

1. Build a query that returns at least one number. You can build it either in the [query builder](../query-builder/editor.md) or in the [native query editor](../native-editor/writing-sql.md).

   ![Number query](https://cdn.metabase.com/docs/138914ffc8afe1d48dd261f73e31aa2f3024832365723e88298118399ea183f9/number-query.png)

2. Run the query:

   - If you're in the query builder, click **Visualize**;
   - If you're in the native editor, click **Run query**.

3. If the "Number" visualization has not already been applied by default, change the visualization type by clicking **Visualization** in the bottom left and selecting "Number" from the sidebar.

   ![Number type](https://cdn.metabase.com/docs/7601184c5671b46a6df8eb0afc18a8f3886721248afb473291b245389fc49fe9/number-type.png)

4. If your query returns multiple values, you might need to manually select which value to display as the big number. Open visualization settings by clicking on the **gear** button in the bottom left, and select the **Field to show** in the **Formatting** settings.

## Number chart settings

To open the chart settings, click on the **Gear** icon at the bottom left of the screen.

### Formatting options

In the **Formatting** tab, you can add a prefix or suffix, set the number of decimal places, multiply the number (for example, to convert units), and more. See [Formatting values on a chart](./visualization-settings/formatting.md#number-formatting-options).

![Number format](https://cdn.metabase.com/docs/4ebe9643c584dd3ab9aa8ec89ea51938dee85cc05b7d439a0b0221d280822a0d/number-format.png)

### Conditional colors

To change the color of the displayed number based on the value, go to the **Conditional colors** tab option in chart settings. Add the intervals and the corresponding colors (for example, make the number red if the value is less than 50, and green if it's more than 50). You can leave the lower and/or upper bounds empty.

A bound can also come from your data: hover over the **Min** or **Max** field of the interval, and click the **hexagon** icon (**Pick a dynamic value**). Then select a column with **Value from this question**, or pick a metric, a measure, or a saved question with **Value from another question**. Not every question can be a source: the rules are the same as for [goal lines](./visualization-settings/goal-lines.md#sources-that-can-be-used-for-a-goal). If Metabase can't get a bound's value from another question, it treats the bound as empty.

Metabase gets a bound from another question each time it loads the chart. It runs that question without dashboard filters, so a filter changes the number, but not its bounds. People who view the chart need permission to view the source, or Metabase treats the bound as empty for them. On public links, and in guest embeds, everyone who views the chart gets the bound, unless the embed's token sets a value for any parameter. A locked parameter often keeps each customer to their own data, but Metabase runs the source without it, so in that case Metabase treats every bound from another question as empty.

![Number color](https://cdn.metabase.com/docs/c335ee460284acf88ab8d1a96dfcd96dadd7161e51163f4a718beb2a360c8a9f/number-colors.png)

## Further reading

- [Trend charts](./trend.md)
- [Gauge charts](./gauge.md)
- [Progress bars](./progress-bar.md)
- [Formatting values on a chart](./visualization-settings/formatting.md)
