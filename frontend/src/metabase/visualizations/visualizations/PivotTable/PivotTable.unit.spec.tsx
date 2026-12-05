import { fireEvent, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import { createMockPivotData } from "__support__/pivot";
import { renderWithProviders } from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import * as domUtils from "metabase/utils/dom";
import { QuestionChartSettings } from "metabase/visualizations/components/ChartSettings";
import Visualization from "metabase/visualizations/components/Visualization";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockVisualizationSettings,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  REVIEWS,
  createOrdersCreatedAtDatasetColumn,
  createProductsCategoryDatasetColumn,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { PIVOT_TABLE_BODY_LABEL } from "./constants";
import {
  PIVOT_TABLE_MOCK_DATA,
  PivotTableTestWrapper,
} from "./pivot-table-test-mocks";

registerVisualizations();

// Chart components are loaded on demand. Register them up front so each test
// renders in one pass and can be run on its own.
beforeAll(() => loadVisualizationComponents(["pivot"]));

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});

const { rows, cols, settings } = PIVOT_TABLE_MOCK_DATA;

// 3 isn't a real column, it's a pivot-grouping
const columnIndexes = [0, 1, 2, 4, 5];

const TEST_CASES = [
  { name: "dashboard", isDashboard: true },
  { name: "query builder", isDashboard: false },
];

function setupPivotTable(
  options?: ComponentProps<typeof PivotTableTestWrapper>,
) {
  return renderWithProviders(<PivotTableTestWrapper {...options} />);
}

function setupPivotSettings() {
  const Container = () => {
    const [question, setQuestion] = useState(
      new Question(
        createMockCard({
          dataset_query: Lib.toJsQuery(
            Lib.createTestQuery(SAMPLE_PROVIDER, {
              stages: [
                {
                  source: { type: "table", id: ORDERS_ID },
                  aggregations: [
                    { type: "operator", operator: "count", args: [] },
                  ],
                  breakouts: [
                    {
                      type: "column",
                      fieldId: ORDERS.CREATED_AT,
                      unit: "year",
                    },
                    {
                      type: "column",
                      fieldId: PRODUCTS.CREATED_AT,
                      sourceFieldId: ORDERS.PRODUCT_ID,
                    },
                  ],
                },
              ],
            }),
          ),
          display: "pivot",
          visualization_settings: {},
        }),
        metadata,
      ),
    );

    const onChange = (update: VisualizationSettings) => {
      setQuestion((q) => {
        const newQuestion = q.updateSettings(update);
        return new Question(newQuestion.card(), metadata);
      });
    };

    return (
      <QuestionChartSettings
        onChange={onChange}
        series={[
          {
            card: question.card(),
            data: createMockDatasetData({
              rows: [],
              cols: [
                createOrdersCreatedAtDatasetColumn({ source: "breakout" }),
                createProductsCategoryDatasetColumn({ source: "breakout" }),
                createMockColumn({
                  name: "count",
                  display_name: "Count",
                  field_ref: ["aggregation", 0],
                  source: "aggregation",
                  base_type: "type/Integer",
                  effective_type: "type/Integer",
                }),
                createMockColumn({
                  name: "pivot-grouping",
                  display_name: "pivot-grouping",
                  field_ref: ["expression", "pivot-grouping"],
                  source: "breakout",
                  base_type: "type/Integer",
                  effective_type: "type/Integer",
                }),
              ],
            }),
          },
        ]}
        initial={{ section: "Data" }}
        question={question}
      />
    );
  };

  renderWithProviders(<Container />);
}

describe("Visualizations > PivotTable > PivotTable", () => {
  // we need to mock offsetHeight and offsetWidth to make react-virtualized work with react-dom
  // https://github.com/bvaughn/react-virtualized/issues/493#issuecomment-447014986
  const originalOffsetHeight = Object.getOwnPropertyDescriptor(
    HTMLElement.prototype,
    "offsetHeight",
  ) as number;
  // Unjustified type cast. FIXME
  const originalOffsetWidth = Object.getOwnPropertyDescriptor(
    HTMLElement.prototype,
    "offsetWidth",
  ) as number;

  beforeAll(() => {
    Object.defineProperty(HTMLElement.prototype, "offsetHeight", {
      configurable: true,
      value: 500,
    });
    Object.defineProperty(HTMLElement.prototype, "offsetWidth", {
      configurable: true,
      value: 500,
    });
  });

  afterAll(() => {
    Object.defineProperty(
      HTMLElement.prototype,
      "offsetHeight",
      originalOffsetHeight,
    );
    Object.defineProperty(
      HTMLElement.prototype,
      "offsetWidth",
      originalOffsetWidth,
    );
  });

  it("should keep the theme's px font size that the column widths are measured with", async () => {
    setupPivotTable();
    expect(await screen.findByTestId("pivot-table")).toHaveStyle({
      fontSize: "12px",
    });
  });

  TEST_CASES.forEach((testCase) => {
    describe(` > ${testCase.name}`, () => {
      it("should render pivot table wrapper", async () => {
        setupPivotTable({ isDashboard: testCase.isDashboard });
        expect(await screen.findByTestId("pivot-table")).toBeInTheDocument();
      });

      it("should render column names", () => {
        setupPivotTable({ isDashboard: testCase.isDashboard });

        // all column names except 3, the pivot grouping, should be in the document
        columnIndexes.forEach((colIndex) => {
          expect(
            screen.getByText(cols[colIndex].display_name),
          ).toBeInTheDocument();
        });
      });

      it("should render column values", () => {
        setupPivotTable({ isDashboard: testCase.isDashboard });

        rows.forEach((rowData) => {
          columnIndexes.forEach((colIndex) => {
            expect(screen.getByTestId("pivot-table")).toHaveTextContent(
              rowData[colIndex].toString(),
            );
          });
        });
      });

      it("should collapse columns", () => {
        const hiddenSettings = createMockVisualizationSettings({
          ...settings,
          "pivot_table.collapsed_rows": {
            rows: [cols[0].name, cols[1].name, cols[2].name],
            value: ["2"],
          },
        });

        setupPivotTable({
          initialSettings: hiddenSettings,
          isDashboard: testCase.isDashboard,
        });

        const COLLAPSED_COLUMN_INDEX = 1;

        rows.forEach((row) => {
          const totalsElement = screen.getByText(
            `Totals for ${row[COLLAPSED_COLUMN_INDEX]}`,
          );
          expect(totalsElement).toBeInTheDocument();

          const totalsContainer = screen.getByTestId(
            `${row[COLLAPSED_COLUMN_INDEX]}-toggle-button`,
          );

          expect(
            within(totalsContainer).getByRole("img", {
              name: /add/i,
            }),
          ).toBeInTheDocument();
        });
      });

      it("expanding collapsed columns", async () => {
        const hiddenSettings = createMockVisualizationSettings({
          ...settings,
          "pivot_table.collapsed_rows": {
            rows: [cols[0].name, cols[1].name, cols[2].name],
            value: ["2"],
          },
        });

        setupPivotTable({
          initialSettings: hiddenSettings,
          isDashboard: testCase.isDashboard,
        });

        const COLLAPSED_COLUMN_INDEX = 1;

        const LAST_ROW = rows[3];

        // Find and click the toggle button to expand the last row
        // as it's the easiest to make assertions on
        const toggleButton = screen.getByTestId(
          `${LAST_ROW[COLLAPSED_COLUMN_INDEX]}-toggle-button`,
        );

        expect(
          within(toggleButton).getByRole("img", { name: /add/i }),
        ).toBeInTheDocument();

        await userEvent.click(toggleButton);

        //Ensure that collapsed data is now visible
        columnIndexes.forEach((columnIndex) => {
          expect(
            screen.getByText(LAST_ROW[columnIndex].toString()),
          ).toBeInTheDocument();
        });
      });
    });
  });

  describe("body cell click (#79023)", () => {
    // The click payload must identify the aggregation column so drills like
    // "See these X" can lift the aggregation's inner filter (e.g. CountIf's
    // `[Source] = "Invite"`). Without `column` set, and without each `data`
    // entry carrying its resolved `col`, the underlying-records drill can't
    // find the aggregation ref and drops the inner filter.
    it("resolves the aggregation column and enriches the data/dimensions arrays", async () => {
      const onVisualizationClick = jest.fn();
      setupPivotTable({ onVisualizationClick });

      // The value 111 is the aggregation-1 cell for the first breakout row (foo1/bar1/baz1).
      await userEvent.click(await screen.findByText("111"));

      expect(onVisualizationClick).toHaveBeenCalledTimes(1);
      const clicked = onVisualizationClick.mock.calls[0][0];

      expect(clicked.column).toMatchObject({
        name: "aggregation-1",
        source: "aggregation",
      });
      expect(clicked.value).toBe(111);

      // Each `data` entry must have `col` resolved from its `colIdx` — the split
      // if/else in getCellClickHandler is what enables this for value-cell clicks
      // that carry both a top-level `colIdx` and a pre-built `data` array.
      expect(clicked.data).toEqual(
        expect.arrayContaining([
          expect.objectContaining({
            col: expect.objectContaining({ name: "aggregation-1" }),
            value: 111,
          }),
          expect.objectContaining({
            col: expect.objectContaining({ name: "field-123" }),
            value: "foo1",
          }),
        ]),
      );

      // Breakout dimensions must carry column metadata so the drill can filter by them.
      expect(clicked.dimensions).toEqual(
        expect.arrayContaining([
          expect.objectContaining({
            column: expect.objectContaining({ name: "field-123" }),
            value: "foo1",
          }),
        ]),
      );
    });
  });

  describe("scrollbar alignment", () => {
    it("should reduce top header width by scrollbar size when body has vertical scrollbar", () => {
      const scrollBarSize = 15;
      jest.spyOn(domUtils, "getScrollBarSize").mockReturnValue(scrollBarSize);

      // Use a small height to force vertical scrolling (4 rows * 30px = 120px body content)
      const { rerender } = setupPivotTable({ height: 100 });

      const getTopHeaderWidth = () => {
        const topHeader = screen.getByLabelText("pivot-table-top-header");
        return parseInt(topHeader.style.minWidth);
      };

      const widthWithScrollbar = getTopHeaderWidth();

      // Re-render with enough height that no vertical scrollbar is needed
      rerender(<PivotTableTestWrapper height={500} />);

      const widthWithoutScrollbar = getTopHeaderWidth();

      expect(widthWithoutScrollbar - widthWithScrollbar).toBe(scrollBarSize);

      jest.restoreAllMocks();
    });
  });
});

describe("Visualizations > PivotTable > Chart Settings", () => {
  it("should allow you to update a column name", async () => {
    setupPivotSettings();
    await userEvent.click(
      await screen.findByTestId("Category-settings-button"),
    );
    await userEvent.type(
      await screen.findByDisplayValue("Category"),
      " Updated",
    );
    await userEvent.click(await screen.findByText("Count"));
    expect(await screen.findByText("Category Updated")).toBeInTheDocument();
  });
});

describe("Visualizations > PivotTable > Visualization", () => {
  mockGetBoundingClientRect({ width: 600, height: 400 });

  const ratingColumn = createMockColumn({
    name: "RATING",
    display_name: "Rating",
    base_type: "type/Integer",
    effective_type: "type/Integer",
    source: "breakout",
    field_ref: ["field", REVIEWS.RATING, null],
  });
  const createdAtColumn = createMockColumn({
    name: "CREATED_AT",
    display_name: "Created At: Month",
    base_type: "type/DateTime",
    effective_type: "type/DateTime",
    source: "breakout",
    unit: "month",
    field_ref: ["field", REVIEWS.CREATED_AT, { "temporal-unit": "month" }],
  });
  const countColumn = createMockColumn({
    name: "count",
    display_name: "Count",
    base_type: "type/BigInteger",
    effective_type: "type/BigInteger",
    source: "aggregation",
    field_ref: ["aggregation", 0],
  });
  // Many months, so the row totals are far to the right
  const months = Array.from(
    { length: 48 },
    (_value, index) =>
      `${2022 + Math.floor(index / 12)}-${String((index % 12) + 1).padStart(2, "0")}-01T00:00:00Z`,
  );

  type SetupOpts = { isDashboard: boolean };

  function setupWideTable({ isDashboard }: SetupOpts) {
    const pivotOptions = { pivot_rows: [0], pivot_cols: [1] };
    const data = createMockPivotData({
      breakouts: [ratingColumn, createdAtColumn],
      aggregations: [countColumn],
      rows: months.flatMap((month, index) => [
        [1, month, index + 1],
        [2, month, index + 2],
      ]),
      ...pivotOptions,
    });
    renderWithProviders(
      <Visualization
        isDashboard={isDashboard}
        rawSeries={[
          {
            card: createMockCard({
              display: "pivot",
              visualization_settings: {
                "pivot_table.column_split": {
                  rows: ["RATING"],
                  columns: ["CREATED_AT"],
                  values: ["count"],
                },
              },
            }),
            data: createMockDatasetData(data),
          },
        ]}
      />,
    );
  }

  it.each([{ isDashboard: true }, { isDashboard: false }])(
    "scrolls horizontally to the row totals when the columns overflow (isDashboard: $isDashboard)",
    async ({ isDashboard }) => {
      setupWideTable({ isDashboard });

      const body = await screen.findByLabelText(PIVOT_TABLE_BODY_LABEL);
      const topHeader = screen.getByLabelText("pivot-table-top-header");
      expect(within(topHeader).getByText("January 2022")).toBeInTheDocument();
      expect(
        within(topHeader).queryByText("Row totals"),
      ).not.toBeInTheDocument();

      body.scrollLeft = 10000;
      fireEvent.scroll(body);

      expect(
        await within(topHeader).findByText("Row totals"),
      ).toBeInTheDocument();
      expect(
        within(topHeader).queryByText("January 2022"),
      ).not.toBeInTheDocument();
    },
  );

  it("keeps a usable multi-column pivoted area and unclipped inner scrollbar when main horizontal overflow is active (metabase#88841)", async () => {
    const scrollBarSize = 15;
    jest.spyOn(domUtils, "getScrollBarSize").mockReturnValue(scrollBarSize);

    // 12 row columns (24 + 12 * 80 = 984px) overflow even a 1000px container,
    // triggering main horizontal scrolling with less than one column left for body.
    const extraRowColumns = Array.from({ length: 12 }, (_, idx) =>
      createMockColumn({
        name: `ROW_COL_${idx}`,
        display_name: `Row Column ${idx}`,
        base_type: "type/Text",
        effective_type: "type/Text",
        source: "breakout",
        field_ref: ["field", 1000 + idx, null],
      }),
    );

    const data = createMockPivotData({
      breakouts: [...extraRowColumns, createdAtColumn],
      aggregations: [countColumn],
      rows: months
        .slice(0, 6)
        .map((month, index) => [
          ...extraRowColumns.map((_, i) => `val-${i}`),
          month,
          index + 1,
        ]),
      pivot_rows: extraRowColumns.map((_, i) => i),
      pivot_cols: [extraRowColumns.length],
    });

    renderWithProviders(
      <Visualization
        isDashboard={false}
        rawSeries={[
          {
            card: createMockCard({
              display: "pivot",
              visualization_settings: {
                "pivot_table.column_split": {
                  rows: extraRowColumns.map((col) => col.name),
                  columns: ["CREATED_AT"],
                  values: ["count"],
                },
              },
            }),
            data: createMockDatasetData(data),
          },
        ]}
      />,
    );

    const body = await screen.findByLabelText(PIVOT_TABLE_BODY_LABEL);
    const topHeader = screen.getByLabelText("pivot-table-top-header");

    // The pivoted body area should still reserve MIN_USABLE_BODY_WIDTH (240px),
    // not collapse to a single 100px column.
    expect(parseInt(body.style.width, 10)).toBe(240);
    expect(within(topHeader).getByText("January 2022")).toBeInTheDocument();
    expect(within(topHeader).getByText("February 2022")).toBeInTheDocument();

    // Body height must reserve space for the outer horizontal scrollbar
    // (1000px container - 30px top header - 15px outer scrollbar) so the
    // inner horizontal scrollbar is not clipped.
    expect(parseInt(body.style.height, 10)).toBe(1000 - 30 - scrollBarSize);

    jest.restoreAllMocks();
  });

  it("caps overflow body width to full body width when there is only a single value column (metabase#88841)", async () => {
    const extraRowColumns = Array.from({ length: 12 }, (_, idx) =>
      createMockColumn({
        name: `SINGLE_VAL_ROW_${idx}`,
        display_name: `Single Val Row ${idx}`,
        base_type: "type/Text",
        effective_type: "type/Text",
        source: "breakout",
        field_ref: ["field", 2000 + idx, null],
      }),
    );

    const data = createMockPivotData({
      breakouts: extraRowColumns,
      aggregations: [countColumn],
      rows: [[...extraRowColumns.map((_, i) => `val-${i}`), 42]],
      pivot_rows: extraRowColumns.map((_, i) => i),
      pivot_cols: [],
    });

    renderWithProviders(
      <Visualization
        isDashboard={false}
        rawSeries={[
          {
            card: createMockCard({
              display: "pivot",
              visualization_settings: {
                "pivot_table.column_split": {
                  rows: extraRowColumns.map((col) => col.name),
                  columns: [],
                  values: ["count"],
                },
              },
            }),
            data: createMockDatasetData(data),
          },
        ]}
      />,
    );

    const body = await screen.findByLabelText(PIVOT_TABLE_BODY_LABEL);
    expect(parseInt(body.style.width, 10)).toBe(100);
  });

  it("shows an error for the results of a native query", async () => {
    renderWithProviders(
      <Visualization
        rawSeries={[
          {
            card: createMockCard({
              display: "pivot",
              dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
                query: "select 1",
              }),
            }),
            data: createMockDatasetData({
              cols: [
                createMockColumn({
                  name: "1",
                  display_name: "1",
                  base_type: "type/Integer",
                  source: "native",
                }),
              ],
              rows: [[1]],
            }),
          },
        ]}
      />,
    );

    expect(
      await screen.findByText(
        "Pivot tables are only supported for questions built in the query builder.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("pivot-table")).not.toBeInTheDocument();
  });
});
