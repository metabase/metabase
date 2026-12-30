import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import { act, screen, waitFor, within } from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DatasetColumn,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockInsight,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["smartscalar"]));

const CREATED_AT = createMockColumn({
  name: "CREATED_AT",
  display_name: "Created At: Month",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
  source: "breakout",
  unit: "month",
});

const COUNT = createMockColumn({
  name: "count",
  display_name: "Count",
  base_type: "type/BigInteger",
  source: "aggregation",
});

const SUM = createMockColumn({
  name: "sum",
  display_name: "Sum of Total",
  base_type: "type/Float",
  source: "aggregation",
});

const MEGA_COUNT = createMockColumn({
  name: "Mega Count",
  display_name: "Mega Count",
  base_type: "type/BigInteger",
  source: "aggregation",
});

// The last four months match the sample database, so the numbers match the
// e2e test this replaces. 49 months span 48 periods.
type MonthRow = [month: string, count: number, sum: number];

const LAST_MONTHS: MonthRow[] = [
  ["2029-01-01T00:00:00", 512, 52249.59],
  ["2029-02-01T00:00:00", 543, 50000.5],
  ["2029-03-01T00:00:00", 527, 45683.68],
  ["2029-04-01T00:00:00", 344, 30759.47],
];

function getRows(): RowValues[] {
  const earlierMonths = Array.from({ length: 45 }, (_, index): MonthRow => {
    const date = new Date(Date.UTC(2025, 3 + index, 1));
    const month = date.toISOString().slice(0, 19);
    return [month, 100 + index, 1000 + index];
  });
  return [...earlierMonths, ...LAST_MONTHS].map(([month, count, sum]) => [
    month,
    count,
    sum,
    count * 10000,
  ]);
}

const COUNT_SPEC = { type: "operator", operator: "count", args: [] } as const;

function getCard(settings: VisualizationSettings = {}) {
  return createMockCard({
    id: 13710,
    name: "13710",
    display: "smartscalar",
    visualization_settings: settings,
    dataset_query: Lib.toJsQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [
              COUNT_SPEC,
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "TOTAL" }],
              },
              {
                name: "Mega Count",
                value: {
                  type: "operator",
                  operator: "*",
                  args: [COUNT_SPEC, { type: "literal", value: 10000 }],
                },
              },
            ],
            breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
          },
        ],
      }),
    ),
  });
}

function createDataset(metrics: DatasetColumn[], rows: RowValues[]) {
  return createMockDataset({
    data: {
      cols: [CREATED_AT, ...metrics],
      rows,
      insights: metrics.map((col) =>
        createMockInsight({ col: col.name, unit: "month" }),
      ),
    },
    row_count: rows.length,
  });
}

const DATASET = createDataset([COUNT, SUM, MEGA_COUNT], getRows());

async function setupTrend(settings?: VisualizationSettings) {
  await setup({
    card: getCard(settings),
    dataset: DATASET,
    // runs the query as soon as the summary changes, like the sample database
    database: createSampleDatabase({ auto_run_queries: true }),
  });
  await screen.findByTestId("scalar-container");
  await userEvent.click(screen.getByTestId("viz-settings-button"));
  return screen.findByTestId("chartsettings-sidebar");
}

function getSidebar() {
  return screen.getByTestId("chartsettings-sidebar");
}

function getScalarContainer() {
  return within(screen.getByTestId("scalar-container"));
}

function getPreviousValue() {
  return within(screen.getByTestId("scalar-previous-value"));
}

async function openComparisonMenu(buttonText: string | RegExp) {
  await userEvent.click(within(getSidebar()).getByText(buttonText));
  return screen.findByRole("menu");
}

async function pickPrimaryNumber(from: string, to: string) {
  const fieldPicker = within(
    screen.getByTestId("chartsettings-field-picker"),
  ).getByRole("combobox");
  expect(fieldPicker).toHaveValue(from);
  await userEvent.click(fieldPicker);
  await userEvent.click(
    within(await screen.findByRole("listbox")).getByRole("option", {
      name: to,
    }),
  );
}

describe("QueryBuilder > trend chart settings", () => {
  mockGetBoundingClientRect({ width: 1000, height: 800 });

  it("should change the primary number and the comparison from the data settings", async () => {
    const sidebar = await setupTrend();
    await userEvent.click(within(sidebar).getByText("Data"));

    expect(getScalarContainer().getByText("344")).toBeInTheDocument();
    await userEvent.click(within(sidebar).getByDisplayValue("Count"));
    const listbox = within(await screen.findByRole("listbox"));
    expect(listbox.getAllByRole("option")).toHaveLength(3);
    expect(listbox.getByRole("option", { name: "Count" })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    const sumOption = listbox.getByRole("option", { name: "Sum of Total" });
    expect(sumOption).toHaveAttribute("aria-selected", "false");
    await userEvent.click(sumOption);

    // the default comparison is the previous period, shown inline
    expect(
      await screen.findByText("30,759.47", {}, { timeout: 3000 }),
    ).toBeInTheDocument();
    expect(getScalarContainer().getByText("30,759.47")).toBeInTheDocument();
    expect(getPreviousValue().getByText("-32.67% MoM")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(45,683.68)")).toBeInTheDocument();

    let menu = within(await openComparisonMenu("Previous month"));
    await userEvent.click(menu.getByText("Previous value"));
    expect(await screen.findByText("-32.67% vs. Mar")).toBeInTheDocument();
    expect(getPreviousValue().getByText("-32.67% vs. Mar")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(45,683.68)")).toBeInTheDocument();

    menu = within(await openComparisonMenu("Previous value"));
    const input = menu.getByRole("textbox");
    await userEvent.click(input);
    await userEvent.type(input, "100");
    // clamped to the number of months in the results
    await waitFor(() => expect(input).toHaveValue("48"));

    await userEvent.click(input);
    await userEvent.type(input, "0");
    await waitFor(() => expect(input).toHaveValue("2"));

    // the dot is ignored
    await userEvent.click(input);
    await userEvent.type(input, "1.2");
    await waitFor(() => expect(input).toHaveValue("12"));

    await userEvent.click(input);
    await userEvent.type(input, "3{enter}");
    expect(await screen.findByText("-41.13% vs. Jan")).toBeInTheDocument();
    expect(getPreviousValue().getByText("-41.13% vs. Jan")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(52,249.59)")).toBeInTheDocument();
  });

  it("should compare to a custom value and to another column", async () => {
    await setupTrend({
      "scalar.field": "sum",
      "scalar.comparisons": [{ id: "1", type: "periodsAgo", value: 3 }],
    });
    await userEvent.click(within(getSidebar()).getByText("Data"));

    let menu = within(await openComparisonMenu("3 months ago"));
    await userEvent.click(menu.getByText("Custom value…"));
    await userEvent.click(menu.getByLabelText("Back"));
    await userEvent.click(menu.getByText("Custom value…"));
    await userEvent.type(menu.getByLabelText("Label"), "My Goal");
    await userEvent.clear(menu.getByLabelText("Value"));
    await userEvent.type(menu.getByLabelText("Value"), "42000");
    await userEvent.click(menu.getByRole("button", { name: "Done" }));

    expect(await screen.findByText("-26.76% vs. My Goal")).toBeInTheDocument();
    expect(
      getPreviousValue().getByText("-26.76% vs. My Goal"),
    ).toBeInTheDocument();
    expect(getPreviousValue().getByText("(42,000)")).toBeInTheDocument();

    menu = within(await openComparisonMenu("(My Goal)"));
    expect(menu.getByLabelText("Back")).toBeInTheDocument();
    expect(menu.getByLabelText("Label")).toHaveValue("My Goal");
    expect(menu.getByLabelText("Value")).toHaveValue("42000");
    await userEvent.click(menu.getByRole("button", { name: "Back" }));

    await userEvent.click(menu.getByText("Value from another column…"));
    // a new "another column" form opens its column options by itself
    const megaCountOption = await screen.findByRole("option", {
      name: "Mega Count",
    });
    expect(megaCountOption).toBeVisible();
    await userEvent.click(megaCountOption);
    await userEvent.click(menu.getByRole("button", { name: "Done" }));

    expect(
      await screen.findByText("-99.11% vs. Mega Count"),
    ).toBeInTheDocument();
    expect(
      getPreviousValue().getByText("-99.11% vs. Mega Count"),
    ).toBeInTheDocument();
    expect(getPreviousValue().getByText("(3,440,000)")).toBeInTheDocument();

    menu = within(await openComparisonMenu("(Mega Count)"));
    await userEvent.click(menu.getByRole("combobox", { name: "Column" }));
    await userEvent.click(await screen.findByRole("option", { name: "Count" }));
    await userEvent.click(menu.getByRole("button", { name: "Done" }));

    expect(await screen.findByText("+8,841.71% vs. Count")).toBeInTheDocument();
    expect(
      getPreviousValue().getByText("+8,841.71% vs. Count"),
    ).toBeInTheDocument();
    expect(getPreviousValue().getByText("(344)")).toBeInTheDocument();
  });

  it("should add up to 3 comparisons and remove them", async () => {
    await setupTrend();

    const comparisonList = () => within(screen.getByTestId("comparison-list"));
    const addButton = () =>
      within(getSidebar()).getByRole("button", { name: "Add comparison" });

    expect(comparisonList().getAllByRole("listitem")).toHaveLength(1);
    expect(getPreviousValue().getByText("-34.72% MoM")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(527)")).toBeInTheDocument();

    await userEvent.click(addButton());
    expect(comparisonList().getAllByRole("listitem")).toHaveLength(2);
    let menu = within(await screen.findByRole("menu"));
    await userEvent.click(menu.getByText("months ago"));
    await waitFor(() =>
      expect(screen.getAllByTestId("scalar-previous-value")).toHaveLength(2),
    );
    let list = within(screen.getByTestId("scalar-comparison-list"));
    expect(list.getByText("vs. Feb")).toBeInTheDocument();
    expect(list.getByText("-36.65% (543)")).toBeInTheDocument();

    await userEvent.click(addButton());
    expect(comparisonList().getAllByRole("listitem")).toHaveLength(3);
    menu = within(await screen.findByRole("menu"));
    await userEvent.click(menu.getByText("Previous value"));
    await waitFor(() =>
      expect(screen.getAllByTestId("scalar-previous-value")).toHaveLength(3),
    );
    list = within(screen.getByTestId("scalar-comparison-list"));
    expect(list.getByText("vs. Mar")).toBeInTheDocument();
    expect(list.getAllByText("-34.72% (527)")).toHaveLength(2);

    expect(addButton()).toBeDisabled();

    const lastComparison = within(comparisonList().getAllByRole("listitem")[2]);
    await userEvent.click(lastComparison.getByLabelText("Remove"));
    await waitFor(() =>
      expect(comparisonList().getAllByRole("listitem")).toHaveLength(2),
    );
    expect(
      comparisonList().queryByText("Previous value"),
    ).not.toBeInTheDocument();
    expect(screen.getAllByTestId("scalar-previous-value")).toHaveLength(2);
    expect(
      within(screen.getByTestId("scalar-comparison-list")).queryByText(
        "vs. Mar",
      ),
    ).not.toBeInTheDocument();
    expect(addButton()).toBeEnabled();
  });

  it("should allow display settings to be changed", async () => {
    await setupTrend();

    const comparisonText = () => getPreviousValue().getByText("-34.72% MoM");
    expect(comparisonText()).toHaveStyle({
      color: "var(--mantine-color-feedback-negative-strong-text)",
    });
    await userEvent.click(within(getSidebar()).getByText("Display"));
    await userEvent.click(
      within(getSidebar()).getByLabelText("Switch positive / negative colors?"),
    );
    await waitFor(() =>
      expect(comparisonText()).toHaveStyle({
        color: "var(--mantine-color-feedback-positive-strong-text)",
      }),
    );

    await userEvent.click(screen.getByTestId("Count-settings-button"));
    expect(getScalarContainer().getByText("344")).toBeInTheDocument();
    const columnSettings = within(await screen.findByRole("dialog"));
    await userEvent.click(
      within(
        columnSettings.getByTestId("chart-settings-widget-number_style"),
      ).getByText("123%"),
    );
    expect(await screen.findByText("34,400%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("34,400%")).toBeInTheDocument();

    await userEvent.click(columnSettings.getByLabelText("Separator style"));
    await userEvent.click(
      await screen.findByRole("option", { name: "100’000.00" }),
    );
    expect(await screen.findByText("34’400%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("34’400%")).toBeInTheDocument();

    const decimals = columnSettings.getByLabelText("Number of decimal places");
    await userEvent.type(decimals, "4");
    await userEvent.tab();
    expect(await screen.findByText("34’400.0000%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("34’400.0000%")).toBeInTheDocument();

    // clearing the decimal places goes back to the default
    await userEvent.clear(decimals);
    await userEvent.tab();
    expect(await screen.findByText("34’400%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("34’400%")).toBeInTheDocument();

    // the minus sign is ignored
    await userEvent.type(decimals, "-4");
    await userEvent.tab();
    expect(await screen.findByText("34’400.0000%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("34’400.0000%")).toBeInTheDocument();

    await userEvent.type(
      columnSettings.getByLabelText("Multiply by a number"),
      "2",
    );
    await userEvent.tab();
    expect(await screen.findByText("68’800.0000%")).toBeInTheDocument();
    expect(getScalarContainer().getByText("68’800.0000%")).toBeInTheDocument();

    await userEvent.type(
      columnSettings.getByLabelText("Add a prefix"),
      "Woah: ",
    );
    await userEvent.tab();
    await waitFor(() =>
      expect(screen.getByTestId("scalar-container")).toHaveTextContent(
        "Woah: 68’800.0000%",
      ),
    );

    await userEvent.type(
      columnSettings.getByLabelText("Add a suffix"),
      " ! cool",
    );
    await userEvent.tab();
    await waitFor(() =>
      expect(screen.getByTestId("scalar-container")).toHaveTextContent(
        "Woah: 68’800.0000% ! cool",
      ),
    );
  });

  it("should compact only the primary number and hide the comparison value", async () => {
    await setupTrend({ "scalar.field": "Mega Count" });
    await userEvent.click(within(getSidebar()).getByText("Display"));

    expect(getScalarContainer().getByText("3,440,000")).toBeInTheDocument();
    expect(screen.getByTestId("scalar-previous-value")).toHaveTextContent(
      "5,270,000",
    );

    const compactToggle = within(getSidebar()).getByLabelText("Compact number");
    await userEvent.click(compactToggle);
    expect(await screen.findByText("3.4M")).toBeInTheDocument();
    expect(getScalarContainer().getByText("3.4M")).toBeInTheDocument();
    expect(screen.getByTestId("scalar-previous-value")).toHaveTextContent(
      "5,270,000",
    );

    await userEvent.click(compactToggle);
    expect(await screen.findByText("3,440,000")).toBeInTheDocument();
    expect(getScalarContainer().getByText("3,440,000")).toBeInTheDocument();
    expect(screen.getByTestId("scalar-previous-value")).toHaveTextContent(
      "5,270,000",
    );

    const showValueToggle = within(getSidebar()).getByLabelText(
      "Show comparison value",
    );
    expect(showValueToggle).toBeChecked();
    await userEvent.click(showValueToggle);
    await waitFor(() =>
      expect(screen.getByTestId("scalar-previous-value")).not.toHaveTextContent(
        "5,270,000",
      ),
    );
    expect(screen.getByTestId("scalar-previous-value")).toHaveTextContent(
      "-34.72% MoM",
    );

    expect(showValueToggle).not.toBeChecked();
    await userEvent.click(showValueToggle);
    await waitFor(() =>
      expect(screen.getByTestId("scalar-previous-value")).toHaveTextContent(
        "5,270,000",
      ),
    );
  });

  it("should reset a comparison to another column when it becomes invalid", async () => {
    await setupTrend({
      "scalar.field": "Count",
      "scalar.comparisons": [
        {
          id: "1",
          type: "anotherColumn",
          column: "Mega Count",
          label: "Mega Count",
        },
        { id: "2", type: "staticNumber", value: 400000, label: "Goal" },
      ],
    });
    setupDatasetEndpoint();

    // picking the comparison column as the primary number drops the comparison
    expect(within(getSidebar()).getByText("(Mega Count)")).toBeInTheDocument();
    await pickPrimaryNumber("Count", "Mega Count");
    await waitFor(() =>
      expect(screen.getByTestId("scalar-value")).toHaveTextContent(
        /^3,440,000$/,
      ),
    );
    expect(
      getPreviousValue().queryByText(/Mega Count/),
    ).not.toBeInTheDocument();
    expect(getPreviousValue().getByText("+760% vs. Goal")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(400,000)")).toBeInTheDocument();

    // a single invalid comparison goes back to the previous period
    const menu = within(await openComparisonMenu(/Custom value/));
    await userEvent.click(menu.getByRole("button", { name: "Back" }));
    await userEvent.click(menu.getByText("Value from another column…"));
    const countOption = await screen.findByRole("option", { name: "Count" });
    expect(countOption).toBeVisible();
    await userEvent.click(countOption);
    await userEvent.click(menu.getByRole("button", { name: "Done" }));

    expect(
      within(screen.getByTestId("chartsettings-field-picker")).getByRole(
        "combobox",
      ),
    ).toHaveValue("Mega Count");
    await pickPrimaryNumber("Mega Count", "Count");
    await waitFor(() =>
      expect(screen.getByTestId("scalar-value")).toHaveTextContent(/^344$/),
    );
    expect(getPreviousValue().queryByText(/Count/)).not.toBeInTheDocument();
    expect(getPreviousValue().getByText("-34.72% MoM")).toBeInTheDocument();
    expect(getPreviousValue().getByText("(527)")).toBeInTheDocument();

    // removing the comparison column from the query
    const previousMonthMenu = within(
      await openComparisonMenu("Previous month"),
    );
    await userEvent.click(
      previousMonthMenu.getByText("Value from another column…"),
    );
    const sumOption = await screen.findByRole("option", {
      name: "Sum of Total",
    });
    expect(sumOption).toBeVisible();
    await userEvent.click(sumOption);
    await userEvent.click(
      previousMonthMenu.getByRole("button", { name: "Done" }),
    );
    expect(
      await within(getSidebar()).findByText("(Sum of Total)"),
    ).toBeInTheDocument();
    await pickPrimaryNumber("Count", "Mega Count");
    // the comparison is valid before the column is removed
    expect(
      await getPreviousValue().findByText(/vs\. Sum of Total$/),
    ).toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: /Summarize/ }),
    );
    await userEvent.click(await screen.findByLabelText("Remove Sum of Total"));
    expect(await getLastDatasetAggregations()).toEqual(["count", "*"]);
    await waitFor(() =>
      expect(getPreviousValue().getByText("-34.72% MoM")).toBeInTheDocument(),
    );
    expect(screen.getByTestId("scalar-value")).toHaveTextContent(/^3,440,000$/);
    expect(
      getPreviousValue().queryByText(/Sum of Total/),
    ).not.toBeInTheDocument();
    expect(getPreviousValue().getByText("(5,270,000)")).toBeInTheDocument();

    // with no other numeric column, there is no column to compare to
    await userEvent.click(screen.getByLabelText("Remove Count"));
    expect(await getLastDatasetAggregations()).toEqual(["*"]);
    await waitFor(() =>
      expect(screen.queryByLabelText("Remove Count")).not.toBeInTheDocument(),
    );
    await userEvent.click(screen.getByTestId("viz-settings-button"));
    const sidebar = within(await screen.findByTestId("chartsettings-sidebar"));
    expect(sidebar.queryByText(/Sum of Total/)).not.toBeInTheDocument();
    const lastMenu = within(await openComparisonMenu("Previous month"));
    expect(lastMenu.getByText("Previous value")).toBeInTheDocument();
    expect(
      lastMenu.queryByText("Value from another column…"),
    ).not.toBeInTheDocument();
  });
});

describe("QueryBuilder > trend chart > native questions", () => {
  mockGetBoundingClientRect({ width: 1000, height: 800 });

  it("should allow selecting more than 1 comparison (metabase#50686)", async () => {
    await setup({
      card: getNativeCard(
        "select 100 as total, 110 as forecast, 80 as last_year, now() as now",
      ),
      dataset: createMockDataset({
        data: {
          cols: [
            createNativeNumberColumn("TOTAL"),
            createNativeNumberColumn("FORECAST"),
            createNativeNumberColumn("LAST_YEAR"),
            createMockColumn({
              name: "NOW",
              display_name: "NOW",
              base_type: "type/DateTime",
              effective_type: "type/DateTime",
              source: "native",
            }),
          ],
          rows: [[100, 110, 80, "2026-11-30T12:00:00"]],
        },
        row_count: 1,
      }),
    });

    // the default comparison, a single one, renders inline
    expect(
      await getPreviousValue().findByText("(No data)"),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("viz-settings-button"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Add comparison" }),
    );
    const menu = within(await screen.findByRole("menu"));
    await userEvent.click(menu.getByText("Value from another column…"));
    const forecastOption = await screen.findByRole("option", {
      name: "FORECAST",
    });
    expect(forecastOption).toBeVisible();
    await userEvent.click(forecastOption);
    await userEvent.click(menu.getByRole("button", { name: "Done" }));

    const main = within(screen.getByTestId("query-builder-main"));
    // the first comparison is still there
    expect(await main.findByText("N/A (No data)")).toBeInTheDocument();
    expect(main.getByText("-9.09% (110)")).toBeInTheDocument();
    expect(main.getByText("vs. FORECAST")).toBeInTheDocument();
  });

  it("should gracefully handle errors (metabase#42948)", async () => {
    await setup({
      card: getNativeCard(
        "SELECT DATE '2024-05-21' AS created_at, 5 as v UNION ALL SELECT DATE '2024-05-20' , 4 UNION ALL SELECT DATE '2024-05-19' , 3 ORDER BY created_at",
        {
          "scalar.field": "v",
          "scalar.comparisons": [
            {
              id: "1",
              type: "periodsAgo",
              // @ts-expect-error a stored setting that is not a number
              value: "this will cause an error because it is not a number",
            },
          ],
        },
      ),
      dataset: createMockDataset({
        data: {
          cols: [
            createMockColumn({
              name: "CREATED_AT",
              display_name: "CREATED_AT",
              base_type: "type/Date",
              effective_type: "type/Date",
              source: "native",
            }),
            createNativeNumberColumn("V"),
          ],
          rows: [
            ["2024-05-19", 3],
            ["2024-05-20", 4],
            ["2024-05-21", 5],
          ],
          insights: [createMockInsight({ col: "V", unit: "day" })],
          // the backend sends this only for results it truncated
          rows_truncated: undefined,
        },
        row_count: 3,
      }),
    });

    await userEvent.hover(await screen.findByLabelText("warning icon"));
    expect(
      await within(screen.getByTestId("query-builder-main")).findByText(
        "No integer value supplied for periods ago comparison.",
      ),
    ).toBeInTheDocument();

    // the data is still shown in the table view
    await userEvent.click(screen.getByLabelText("Switch to data"));
    const main = within(screen.getByTestId("query-builder-main"));
    expect(
      await main.findByRole("columnheader", { name: "CREATED_AT" }),
    ).toBeInTheDocument();
    expect(main.getByRole("columnheader", { name: "V" })).toBeInTheDocument();

    // another visualization does not show the error
    await userEvent.click(screen.getByTestId("viz-type-button"));
    await userEvent.click(await screen.findByTestId("Line-button"));
    const chart = await screen.findByTestId("chart-container");
    await waitFor(() => expect(getChartCircles(chart)).toHaveLength(3));
    expect(screen.queryByLabelText("warning icon")).not.toBeInTheDocument();
  });
});

const CHART_CIRCLE_PATH = "M1 0A1 1 0 1 1 1 -0.0001";

function getChartCircles(chart: HTMLElement) {
  return chart.querySelectorAll(`path[d="${CHART_CIRCLE_PATH}"]`);
}

function createNativeNumberColumn(name: string) {
  return createMockColumn({
    name,
    display_name: name,
    base_type: "type/Integer",
    effective_type: "type/Integer",
    source: "native",
  });
}

function getNativeCard(query: string, settings: VisualizationSettings = {}) {
  return createMockCard({
    id: 50686,
    display: "smartscalar",
    query_type: "native",
    visualization_settings: settings,
    dataset_query: Lib.toJsQuery(
      Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query }),
    ),
  });
}

function getDatasetCalls() {
  return fetchMock.callHistory.calls("path:/api/dataset");
}

function getAggregationOperators(call: CallLog): string[] {
  const body = JSON.parse(String(call.options.body));
  return body.stages[0].aggregation.map(([operator]: [string]) => operator);
}

async function getLastDatasetAggregations() {
  await waitFor(() => expect(getDatasetCalls().length).toBeGreaterThan(0));
  await act(() => fetchMock.callHistory.flush(true));
  const calls = getDatasetCalls();
  return getAggregationOperators(calls[calls.length - 1]);
}

/**
 * Stands in for POST /api/dataset after the summary changes: it returns the
 * columns of the aggregations in the query, and no rows for any other query.
 */
function setupDatasetEndpoint() {
  const withoutSum = (row: RowValues) => [row[0], row[1], row[3]];
  const megaCountOnly = (row: RowValues) => [row[0], row[3]];
  const rows = getRows();
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) => {
      const aggregations = getAggregationOperators(call).join(",");
      if (aggregations === "count,*") {
        return createDataset([COUNT, MEGA_COUNT], rows.map(withoutSum));
      }
      if (aggregations === "*") {
        return createDataset([MEGA_COUNT], rows.map(megaCountOnly));
      }
      return createDataset([COUNT, SUM, MEGA_COUNT], []);
    },
  });
}
