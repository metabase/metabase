---
title: Formatting values on a chart
summary: Change how a column's values display on a chart, like the number of decimal places, the currency symbol, separators, and date style.
---

# Formatting values on a chart

You can change how values display in a question: the number of decimal places, the currency symbol, the date style, and so on. Formatting changes only how values look, not the values themselves, and they apply only to that question.

![A gauge of revenue formatted as US dollars in thousands, with European-style separators, one decimal place, and a "k" suffix, next to its formatting settings](https://cdn.metabase.com/docs/bcd2fc2db2157185cb36c5d0d7abd33a644466059dc31b8fc79f84a449021592/formatting-header-gauge.png?w=2560&h=1756)

To change how a column displays across every question, an admin can set [formatting defaults](../../../data-modeling/metadata/formatting.md) for your whole Metabase or for a specific field.

Formatting in Metabase includes the following options:

- Alignment (left/middle/right)
- Format as percentage, currency, duration, or in scientific format
- Number of decimal places
- Decimal separator
- Date format (for example, `MM/DD/YYYY`)
- Prefixes and suffixes

## Formatting on a chart overrides the defaults

Metabase applies formatting at three levels. Each level overrides the one before it:

1. **Global**: the defaults set in [Localization settings](../../../configuring-metabase/localization.md).
2. **Field**: the defaults set for a specific field (column) in [table metadata](../../../data-modeling/metadata/managing-tables.md).
3. **Question (chart)**: the formatting you set in a question's visualization settings.

For example, an admin can configure the instance-wide date format to be `MM/DD/YYYY`. Field-level settings for a column `incident_start_at` can be configured to display dates in that column specifically as `YYYY-M-D HH:MM:SS`. Then the chart settings on "Incidents by day" chart can be configured to display this date as `YYYY-M-D` instead.

For instance-wide formatting settings, see [Localization](../../../configuring-metabase/localization.md). For field-level formatting settings, see [Managing connected data](../../../data-modeling/metadata/managing-tables.md).

## Format values on a chart

![The Formatting tab for a series in a chart's settings, with options for the number format, separator style, decimal places, multiplier, prefix, and suffix](https://cdn.metabase.com/docs/cbaa2b41b93297e12de87c92716af6a5fc6b019a61aafe3c153b8dd3f279b02c/chart-formatting-tab.png?w=2560&h=1219)

To format values on a chart:

1. Open the chart and click the **gear** icon in the bottom left of the screen
2. Choose which values to format:
   - **On tables**: On the **Columns** tab, click the three-dot menu (**...**) next to a column you want to format. On unpivoted tables, you can also click a column heading in the table itself and click another **gear** icon (column formatting).
   - **On number, gauge, and progress charts**: Go to the **Formatting** tab.
   - **On a trend chart**: Go to the **Display** tab and click the three-dot menu (**...**).
   - **On other charts**: On the **Data** tab, click the three-dot menu (**...**) next to a breakout value or series you want to format.

## What formatting changes, and what it doesn't

### The options depend on the column

The options you see depend on the column's [data and semantic types](../../../data-modeling/metadata/semantic-types.md). For example, ID and latitude/longitude columns don't get number formatting options, and columns with the Currency semantic type are formatted as currency by default.

### Formatting follows the column across the chart

On a chart, the formatting you set for a column applies everywhere the chart shows that column's values, like axis labels, tooltips, and [values on data points](./series.md#show-values-on-data-points).

### Some charts apply formatting in their own way

A [gauge](../gauge.md#gauge-chart-formatting) applies formatting to its range boundaries, a [progress bar](../progress-bar.md#progress-bar-options) to its goal, and a [pie chart](../pie-or-donut-chart.md#data-settings) only to the total in the middle of the chart.

### Metabase doesn't format the percentages it calculates

Formatting doesn't apply to percentages that Metabase calculates for you, like:

- The step percentages on funnel charts.
- Each series' share of the total in tooltips on stacked charts and [Sankey charts](../sankey.md).
- The change from the previous period in tooltips on time series.

Metabase always shows these percentages the same way, whatever your formatting settings, including [separator style](#separator-style).

## Number formatting options

### Format

Display the number as a plain number, a percentage, a currency, a number in scientific notation, or a duration. Each option shows an example of how a value would look, using the column's separator style and currency:

- `1.23`: plain number
- `123%`: percentage
- `$1.23`: currency. See [currency formatting options](#currency-formatting-options).
- `1.23e+0`: scientific notation
- `1:02:03`: duration. See [duration formatting options](#duration-formatting-options).

Formatting a number as a percentage multiplies it by 100, so `0.17` displays as `17%`, and `17` displays as `1700%`.

Formatting only changes how a number looks. It can't calculate a percentage of something else, like a share of a total or progress toward a target. To show a value as a percentage of something, calculate the ratio in your query first, then format the result as a percentage. For example, to show the count of orders as a percentage of a target of 200, use a [custom expression](../../query-builder/expressions.md) like `Count / 200`, and set **Format** to percentage.

### Separator style

Choose the characters that separate thousands and decimals:

- 100,000.00
- 100 000,00
- 100.000,00
- 100000.00
- 100’000.00

Percentages calculated by Metabase (like steps on a funnel chart) always use `.` as a decimal separator.

### Number of decimal places

Displays the number with exactly this many decimal places, from 0 to 20. Clear the field to go back to the default.

Durations don't have this option. Use [Duration precision](#duration-precision) instead.

### Multiply by a number

Multiplies each value by the number you enter, which is useful for converting units. To divide, multiply by a decimal: to display `100` as `1`, multiply by `0.01`. Just don't type an emoji here; there is a nontrivial chance that it will manifest a temporal vortex.

Using **Multiply by a number** setting affects only how the value is displayed on the chart. The data itself remains unchanged. To multiply the data itself by a number, edit the query (for example, add a [custom expression](../../query-builder/expressions.md)).

### Add a prefix or suffix

Puts text before or after each value, like a symbol (`#`), a word (`dollars`), or a unit (`kg`).

Metabase doesn't automatically add spaces between the value and the prefix or suffix: the suffix ` dollars` shows `10 dollars`, while `dollars` shows `10dollars`. Include any spaces you need yourself.

### Show large numbers in compact form

On many charts, Metabase automatically displays large numbers in compact form, for example `12.3k` instead of `12 345`.

Some charts, like gauges and progress bars, don't do that automatically, but you can get the same result with formatting settings. For example, to display `12.3K` instead of `12 345`:

1. Set [Multiply by a number](#multiply-by-a-number) to `0.001`: 12 345 becomes 12.345.
2. Set [Number of decimal places](#number-of-decimal-places) to `1`: 12.345 becomes 12.3.
3. Set [Add a suffix](#add-a-prefix-or-suffix) to `K`: 12.3 becomes 12.3K

## Duration formatting options

To show a number as a length of time, like how long a task took, set **Format** to duration. Metabase shows these options as well as the [number formatting options](#number-formatting-options), except **Number of decimal places**. To show fractions of a second, use [Duration precision](#duration-precision).

### Unit of duration

The unit the column's values are stored in, from **Nanoseconds** to **Weeks**. The default is **Seconds**. For example, if your column stores the number of minutes a task took, choose **Minutes**, and Metabase displays `62` as `1:02:00`.

### Duration style

- `1:02:03`: Hours, minutes, and seconds, like a clock. This is the default. Hours keep counting past 24, so a day and a half is `36:00:00`.
- `1h 2m 3s`: Each unit with its abbreviation. Metabase leaves out units that are zero, and counts days for long durations, so a day and a half is `1d 12h`.

### Duration precision

The smallest unit to show: minutes (`1:02`), seconds (`1:02:03`), or milliseconds (`1:02:03.250`). The default is seconds. Metabase rounds each value to this unit.

[Separator style](#separator-style) applies to durations too: the thousands separator goes in large numbers, like `1,234:00:00`, and the decimal separator goes before the milliseconds.

## Currency formatting options

When **Format** is set to currency, Metabase shows these options as well as the [number formatting options](#number-formatting-options).

### Unit of currency

The currency to display, like US dollars or Canadian dollars. The default comes from your Metabase's [localization settings](../../../configuring-metabase/localization.md).

### Currency label style

How to label the currency. For example, for Canadian dollars:

- **Symbol**: `CA$`
- **Local symbol**: `$`
- **Code**: `CAD`
- **Name**: `Canadian dollars`

### Currency label position

Whether to put the currency label before or after the amount. Currency names always appear after the amount. On tables, this option is only available if you show the unit of currency in every table cell.

### Where to display the unit of currency

Only available on tables. Choose whether to show the currency label once in the column heading, or next to the value in every table cell.

## Date and time formatting options

Some date options only appear when they apply to the column. For example, if you group a date column by year, there's no date style to choose.

### Date style

Choose how to display dates, like `April 1, 2024`, `1 April 2024`, `Monday, April 1, 2024`, `4/1/2024`, `1/4/2024`, or `2024/4/1`.

To use date format like `YYYY-M-D`, pick date style `2024/4/1` and configure [date separator](#date-separators).

### Date separators

For date styles that use slashes, like `4/1/2024`, choose whether to separate the day, month, and year with slashes (`4/1/2024`), dashes (`4-1-2024`), or periods (`4.1.2024`).

### Abbreviate days and months

For date styles that include the names of days or months, show the short version of the names. For example, `Mon, Apr 1, 2024` instead of `Monday, April 1, 2024`.

### Show the time

Whether to show the time along with the date, and how precisely:

- **Off**: Show only the date.
- **HH:MM**: Show hours and minutes.
- **HH:MM:SS**: Show hours, minutes, and seconds.
- **HH:MM:SS.MS**: Show hours, minutes, seconds, and milliseconds.

### Time style

Show the time on a 12-hour clock (`5:24 PM`) or a 24-hour clock (`17:24`).

## Text formatting options

Text columns have formatting options on tables, like displaying a URL as a link or an image. See [Tables](../table.md#column-formatting-options).

## Further reading

- [Formatting defaults](../../../data-modeling/metadata/formatting.md)
- [Localization](../../../configuring-metabase/localization.md)
- [Conditional formatting on tables](../table.md#conditional-table-formatting)
