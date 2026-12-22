---
title: Exporting results
summary: Export the results of your questions and dashboards as CSV, Excel, JSON, PDF, or PNG files.
redirect_from:
  - /docs/latest/questions/sharing/exporting-results
---

# Exporting results

## Exporting results of a question

To export the results of a question, click on the **Download** button in the lower right of a question.

![Exporting results of a question](https://cdn.metabase.com/docs/e7442d31ae1651a00b0d380835b84844307c6bd5d56a46a113064c18e373eed4/exporting-the-results-of-a-question.png?w=1768&h=902)

You can export the results of a question as:

- .csv
- .xlsx
- .json
- .png (if a chart)

You can choose between downloading the results as:

- **Formatted**: With any [formatting changes](../data-modeling/metadata/formatting.md) you've applied in Metabase.
- **Unformatted**: Metabase will export the raw results of the question without applying any of the [formatting you applied](../data-modeling/metadata/formatting.md) to the columns in the question. For example, if you formatted a floating point number to display only the first two decimal digits in the table results, exporting the unformatted results would include additional decimal digits (if any) found in the raw results.

If you don't see the option to export results, you may not have [permissions to download results](../permissions/data.md#download-results-permissions).

### Durations in Excel exports

In formatted .xlsx exports, Metabase writes columns formatted as a [duration](./visualizations/visualization-settings/formatting.md#duration-formatting-options) as Excel time values, with a number format that matches the column's duration style and precision. Excel counts durations in hours, even when Metabase shows days: `1d 6h 4m 5s` becomes `30h 4m 5s`. Excel can't display a negative time, so Metabase writes negative durations as text.

### Columns in exports

Exports include the columns shown in the table, in the same order. If you hide or move columns in the table settings, the export does too.

If you add columns to the question later, the export includes them at the end.

When the question displays as a table, exports leave out columns set to [Only in detail views](../data-modeling/metadata/metadata-editing.md#field-visibility). Exports of charts and pivot tables include them.

If you renamed a column in its formatting settings, formatted exports use the new name. Unformatted exports use the original name.

If a column uses [display values](../data-modeling/metadata/metadata-editing.md#display-values), like a Product ID column that shows product names, the export includes the display values instead of the original values, even when unformatted.

These rules also apply to dashboard card downloads and to alert and subscription attachments.

## Copying results of a question

To copy the results of a question to your clipboard, click the **clipboard** icon in the lower right of a question, next to the **Download** button. Metabase copies the columns that are visible in the table. If the question is a chart, Metabase copies the chart as an image.

You can't copy results with more than 1,000,000 cells. If the results are truncated, Metabase copies only the rows that it loaded.

If you don't see the clipboard icon, you may not have [permissions to download results](../permissions/data.md#download-results-permissions).

To copy only some cells from a table, see [Copy cells from a table](./visualizations/table.md#copy-cells-from-a-table).

## Exporting pivot tables

By default, Metabase will export the pivoted results, but you'll have the option to export the unpivoted results.

**Pivot table in Metabase**

![Pivot table in Metabase](https://cdn.metabase.com/docs/f7de87f05570e6e85406f962e47d5107ff2080cd9ffaa320954e06309af47ec0/pivot-table-in-metabase.png?w=3100&h=1956)

**Exported unpivoted results**

![Unpivoted results](https://cdn.metabase.com/docs/7d156753bf66f98e700e4766b0446c96245887190f7baed79d2989bf651d9e41/unpivoted-results.png?w=1266&h=1316)

**Exported pivoted results**

![Pivoted results](https://cdn.metabase.com/docs/188cea0e32e6ddd175ae1b9079dcbd023af9f4cd87fdc2a5536023663a2f3987/pivoted-results.png?w=1924&h=1630)

The pivoted results will display as a flat table in Excel, not a native [Excel PivotTable](https://support.microsoft.com/en-us/excel/overview-of-pivottables-and-pivotcharts).

If you want to use a native Excel PivotTable, you'll instead want to export the raw, unaggregated rows of data that you'll need. That is, you'll want to undo any of the summarizations and groupings in your question, _then_ export the results.

One thing to watch out for: some summarizations in Metabase include implicit joins, so when you drop the summarizations, you may need to join tables to include all of the columns you'll need.

**Raw table** (Orders table including joined Products table):

![Raw table](https://cdn.metabase.com/docs/ebd40a59ed7728ce5c51af589f98b780f2061a4ee9e25e3fa5ce2c1c505b173c/raw-table.png?w=1679&h=649)

The reason Metabase doesn't try to export results as a native Excel PivotTable is that Excel doesn't support all of Metabase's aggregation functions. Trying to reconstruct Metabase pivot tables as Excel PivotTables without these functions can lead to correctness issues, which defeats the purpose of looking at the data in the first place.

## Export limits

### Row limit

By default, Metabase will export the first 1048575 rows of results.

- For CSV and JSON exports, you can increase this limit with an environment variable: [`MB_DOWNLOAD_ROW_LIMIT`](../configuring-metabase/environment-variables.md#mb_download_row_limit). Increasing this limit, however, may impact your Metabase's performance.
- XLSX exports will always be limited to Excel's maximum of 1048575 rows (plus the header row).

### Cell character limit in Excel exports

When exporting results to an Excel document (.xlsx), Metabase will limit the number of characters per cell to 32,767, which is the [character limit enforced by Excel](https://support.microsoft.com/en-us/excel/excel-specifications-and-limits). If you have a bonkers number of characters in a single cell, Metabase will truncate the content to fit within that limit.

## Setting the field separator for CSV exports

By default, Metabase uses a comma (`,`) to separate fields in CSV exports. You can change the separator character with the [`MB_CSV_FIELD_SEPARATOR`](../configuring-metabase/environment-variables.md#mb_csv_field_separator) environment variable. Common alternatives include a semicolon (`;`), used in some locales, and a tab (`\t`).

## Exporting results from document cards

You can download results from charts embedded in [documents](../documents/introduction.md).

To export results from a chart in a document:

1. Hover over the chart in the document.
2. Click on the three dot menu (**...**).
3. Select **Download results**.
4. Choose your format: .csv, .xlsx, or .json.

You can export results as formatted or unformatted (hold `Option` on Mac or `Alt` on Windows when clicking the format).

If you don't see the **Download results** option, you may not have [permissions to download results](../permissions/data.md#download-results-permissions).

## Exporting data via a public link

You can create a [public link](../embedding/public-links.md#public-link-to-export-question-results-in-csv-xlsx-json) that people can use to download data in a specific format, as well as [raw, unformatted question results](../embedding/public-links.md#exporting-raw-unformatted-question-results).

## Exporting question data via alerts

You can also export data by setting up an [alert](./alerts.md).

## Exporting results of a dashboard

You can export the results of a dashboard and its cards in different ways:

- [Export dashboard as PDF](#export-dashboard-as-pdf)
- [Exporting dashboard card](#exporting-results-of-a-dashboard-card)
- [Exporting via dashboard subscriptions](#exporting-results-of-a-dashboard-via-dashboard-subscriptions)

### Export dashboard as PDF

To export a dashboard as a PDF, click **Share**, then select **Export as PDF**. On dashboards with multiple tabs, select **Export tab as PDF** to export the current tab.

![Exporting a dashboard as a PDF](https://cdn.metabase.com/docs/4b89590f40f3d147962db50a171e20c8f98e26dbacd4c251c0b0f6ff17674ee6/export-dashboard-as-pdf.png?w=1630&h=406)

The PDF will only include screenshots of the charts as they are visible on the dashboard.

To get a PDF of a dashboard delivered on a schedule, [attach a PDF to a dashboard subscription](../dashboards/subscriptions.md#attach-a-pdf-of-the-dashboard).

### Exporting results of a dashboard card

To export the results of a particular card, hover over the dashboard card, click on the three dot menu (**...**), and select **Download results**.

![Export results of a dashboard card](https://cdn.metabase.com/docs/db4d56ec13feba7de2c6d886dd990668230e44523dfa22ab7d2a18548e03b804/download-card-results.png?w=2196&h=804)

From here you can select:

- .csv
- .xlsx
- .json
- .png (if a chart)

To export the raw, unformatted results, hold down the `Option` key for Macs, or `Alt` key for Windows, then click on the download file format.

If you don't see this option, you may not have [permissions to download results](../permissions/data.md#download-results-permissions).

### Exporting results of a dashboard via dashboard subscriptions

You can use [dashboard subscriptions](../dashboards/subscriptions.md) to regularly export data from all questions on a dashboard, and include those results as an attachment. You can also [attach a PDF](../dashboards/subscriptions.md#attach-a-pdf-of-the-dashboard) of the entire dashboard.

## Remove Metabase branding from exports

By default, data exports (PDFs, PNGs, alert and subscription emails, etc.) feature Metabase branding, like this "Made with Metabase" logo:

![Question with Metabase logo](https://cdn.metabase.com/docs/e603629bd4f7c3301853bcd7e4e2d3a9b42857f53a73fbee23571542f04cbd7e/question-with-metabase-logo.png?w=2868&h=1288)

To remove the Metabase logo and branding on exports, you'll need to subscribe to a [Pro or Enterprise plan](https://www.metabase.com/pricing).

## Further reading

- [Alerts](./alerts.md)
- [Dashboard subscriptions](../dashboards/subscriptions.md)
- [Tables](./visualizations/table.md)
