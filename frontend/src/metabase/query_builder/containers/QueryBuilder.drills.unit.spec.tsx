import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  Dataset,
  DatasetColumn,
  FieldId,
  RowValue,
  TestQuerySpec,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE,
  PEOPLE_ID,
  PRODUCTS,
  PRODUCTS_ID,
  REVIEWS,
  REVIEWS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  type ChartElement,
  assertTooltip,
  clickCell,
  closeDrillPopover,
  expectHeaderIcons,
  expectTexts,
  getChartElementPoint,
  getChartInstance,
  getSeriesColor,
  matchesShape,
  moveChartPointer,
  setup,
} from "./test-utils";

registerVisualizations();

/** The e2e instance has x-rays on, which enables the automatic insights drill */
const XRAY_SETTINGS = { "enable-xrays": true };

const SAMPLE_FIELDS = checkNotNull(createSampleDatabase().tables).flatMap(
  (table) => table.fields ?? [],
);

/** A result column of a sample database field, as the backend returns it */
function fieldColumn(
  fieldId: FieldId,
  opts: Partial<DatasetColumn> = {},
): DatasetColumn {
  const field = checkNotNull(
    SAMPLE_FIELDS.find((field) => field.id === fieldId),
  );
  return createMockColumn({
    id: fieldId,
    name: field.name,
    display_name: field.display_name,
    table_id: Number(field.table_id),
    base_type: field.base_type,
    effective_type: field.effective_type,
    semantic_type: field.semantic_type,
    fk_target_field_id: field.fk_target_field_id,
    source: "fields",
    field_ref: ["field", fieldId, null],
    ...opts,
  });
}

/**
 * A column of the Products table joined to Orders under the "Products" alias,
 * with the join keys the backend sends with it
 */
function joinedProductsColumn(
  fieldId: FieldId,
  opts: Partial<DatasetColumn> = {},
): DatasetColumn {
  const column = fieldColumn(fieldId);
  return Object.assign(
    fieldColumn(fieldId, {
      display_name: `Products → ${column.display_name}`,
      field_ref: [
        "field",
        fieldId,
        {
          "join-alias": "Products",
          ...(opts.unit ? { "temporal-unit": opts.unit } : {}),
        },
      ],
      ...opts,
    }),
    {
      "lib/source": "source/joins",
      "lib/join-alias": "Products",
      "lib/original-join-alias": "Products",
    },
  );
}

/**
 * A column of the Products table that Orders reaches through its Product ID,
 * with the keys the backend sends with it
 */
function implicitProductsColumn(
  fieldId: FieldId,
  opts: Partial<DatasetColumn> = {},
): DatasetColumn {
  const column = fieldColumn(fieldId);
  return Object.assign(
    fieldColumn(fieldId, {
      display_name: `Product → ${column.display_name}`,
      fk_field_id: ORDERS.PRODUCT_ID,
      field_ref: [
        "field",
        fieldId,
        {
          "source-field": ORDERS.PRODUCT_ID,
          ...(opts.unit ? { "temporal-unit": opts.unit } : {}),
        },
      ],
      ...opts,
    }),
    { "lib/source": "source/implicitly-joinable" },
  );
}

function countColumn(opts: Partial<DatasetColumn> = {}) {
  return createMockColumn({
    name: "count",
    display_name: "Count",
    base_type: "type/BigInteger",
    effective_type: "type/BigInteger",
    semantic_type: "type/Quantity",
    source: "aggregation",
    field_ref: ["aggregation", 0],
    ...opts,
  });
}

function createDataset(cols: DatasetColumn[], rows: RowValue[][]): Dataset {
  return createMockDataset({
    data: createMockDatasetData({ cols, rows }),
    row_count: rows.length,
  });
}

interface QuestionCardOpts {
  query: TestQuerySpec;
  display?: Card["display"];
  visualizationSettings?: VisualizationSettings;
}

/** A saved question, which keeps its display when its results come back */
function createQuestionCard({
  query,
  display = "table",
  visualizationSettings = {},
}: QuestionCardOpts): Card {
  return createMockCard({
    id: 1,
    name: "Question",
    display,
    dataset_query: Lib.toJsQuery(Lib.createTestQuery(SAMPLE_PROVIDER, query)),
    visualization_settings: visualizationSettings,
  });
}

function getRunBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body));
}

function getRunBodies(): unknown[] {
  return fetchMock.callHistory
    .calls("path:/api/dataset", { method: "POST" })
    .map(getRunBody);
}

/**
 * Answers the next runs with `dataset` only when the single stage of the run
 * has the shape of `stage`. Any other run fails. Earlier runs are forgotten,
 * so `waitForRun` looks at the runs of the drilled question only.
 */
function setupDrillRun(stage: object, dataset: Dataset) {
  const expectedBody = { stages: [stage] };
  fetchMock.callHistory.clear();
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) =>
      matchesShape(getRunBody(call), expectedBody)
        ? dataset
        : { status: 400, body: { message: "unexpected query" } },
  });
  return expectedBody;
}

async function waitForRun(expectedBody: object) {
  await waitFor(() => expect(getRunBodies()).toHaveLength(1));
  expect(getRunBodies()[0]).toMatchObject(expectedBody);
}

async function clickColumnHeader(name: string) {
  await closeDrillPopover();
  const headerCell = await screen.findByRole("columnheader", { name });
  await userEvent.click(within(headerCell).getByText(name));
  return screen.findByTestId(`click-actions-popover-content-for-${name}`);
}

const NUMBER_FILTERS = [">", "<", "=", "≠"];
const DATE_FILTERS = ["Before", "After", "On", "Not on"];

const LONG_BODY =
  "Ad perspiciatis quis et consectetur. Laboriosam fuga voluptas ut et.";

const REVIEWS_COLS = [
  fieldColumn(REVIEWS.ID),
  fieldColumn(REVIEWS.PRODUCT_ID),
  fieldColumn(REVIEWS.REVIEWER),
  fieldColumn(REVIEWS.RATING),
  fieldColumn(REVIEWS.BODY),
  fieldColumn(REVIEWS.CREATED_AT),
];

// The clicked cells are in the second row, so a drill of the first row
// cannot pass
const REVIEWS_DATASET = createDataset(REVIEWS_COLS, [
  [
    11,
    7,
    "xavier",
    4,
    "Reprehenderit sed ut iure et molestias.",
    "2026-02-01T10:00:00",
  ],
  [12, 3, "christ", 5, LONG_BODY, "2026-05-15T20:25:48"],
  [13, 7, "cameron", 2, "Et sit ut et non.", "2027-07-21T08:00:00"],
]);

const REVIEWS_CARD = createQuestionCard({
  query: { stages: [{ source: { type: "table", id: REVIEWS_ID }, limit: 3 }] },
});

const MONTHS = [
  "2025-04-01T00:00:00",
  "2025-05-01T00:00:00",
  "2025-06-01T00:00:00",
];
const CATEGORIES = ["Doohickey", "Gadget", "Gizmo", "Widget"];

const ORDERS_BY_MONTH_AND_CATEGORY_QUERY: TestQuerySpec = {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: [{ type: "operator", operator: "count" }],
      breakouts: [
        {
          type: "column",
          name: "CREATED_AT",
          sourceFieldId: ORDERS.PRODUCT_ID,
          unit: "month",
        },
        { type: "column", name: "CATEGORY", sourceFieldId: ORDERS.PRODUCT_ID },
      ],
    },
  ],
};

const ORDERS_BY_MONTH_AND_CATEGORY_DATASET = createDataset(
  [
    implicitProductsColumn(PRODUCTS.CREATED_AT, {
      source: "breakout",
      unit: "month",
      display_name: "Product → Created At: Month",
    }),
    implicitProductsColumn(PRODUCTS.CATEGORY, { source: "breakout" }),
    countColumn(),
  ],
  MONTHS.flatMap((month, monthIndex) =>
    CATEGORIES.map((category, categoryIndex) => [
      month,
      category,
      10 + monthIndex * 4 + categoryIndex,
    ]),
  ),
);

const PRODUCTS_BY_CATEGORY_QUERY: TestQuerySpec = {
  stages: [
    {
      source: { type: "table", id: PRODUCTS_ID },
      aggregations: [{ type: "operator", operator: "count" }],
      breakouts: [{ type: "column", name: "CATEGORY" }],
    },
  ],
};

const PRODUCTS_BY_CATEGORY_DATASET = createDataset(
  [fieldColumn(PRODUCTS.CATEGORY, { source: "breakout" }), countColumn()],
  [
    ["Doohickey", 42],
    ["Gadget", 53],
    ["Gizmo", 51],
    ["Widget", 54],
  ],
);

/** Two states, drawn as boxes. d3 wants the outer ring clockwise. */
const US_STATES_GEOJSON = {
  type: "FeatureCollection",
  features: [
    { key: "CA", name: "California", box: [-124, 33, -115, 41] },
    { key: "TX", name: "Texas", box: [-106, 26, -94, 36] },
  ].map(({ key, name, box: [west, south, east, north] }) => ({
    type: "Feature",
    properties: { STATE: key, NAME: name },
    geometry: {
      type: "Polygon",
      coordinates: [
        [
          [west, south],
          [west, north],
          [east, north],
          [east, south],
          [west, south],
        ],
      ],
    },
  })),
};

/** Clicks a bar or a point of a series, by its index from left to right */
async function clickChartElement({
  seriesIndex,
  index,
}: {
  seriesIndex: number;
  index: number;
}) {
  const instance = await getChartInstance();
  const color = getSeriesColor(instance, seriesIndex);
  const point = getChartElementPoint(
    instance,
    (element) => element.style?.fill === color,
    index,
  );
  moveChartPointer(instance, point, { click: true });
}

describe("QueryBuilder > drills", () => {
  mockGetBoundingClientRect({ width: 1000, height: 800 });

  describe("table cell drills", () => {
    it("should display proper drills on cell click for unaggregated query", async () => {
      await setup({
        card: REVIEWS_CARD,
        dataset: REVIEWS_DATASET,
        settings: XRAY_SETTINGS,
      });

      // FK cell drills
      let popover = await clickCell("3");
      expectTexts(popover, ["View this Product's Reviews", "View details"]);

      // Short text cell drills
      popover = await clickCell("christ");
      expectTexts(popover, ["Is christ", "Is not christ", "View details"]);

      // Number cell drills
      popover = await clickCell("5");
      expectTexts(popover, [...NUMBER_FILTERS, "View details"]);

      popover = await clickCell(LONG_BODY);
      expectTexts(popover, ["Contains…", "Does not contain…", "View details"]);

      popover = await clickCell("May 15, 2026, 8:25 PM");
      expectTexts(popover, [...DATE_FILTERS, "View details"]);

      popover = await clickColumnHeader("ID");
      expectHeaderIcons(popover);
      expectTexts(popover, ["Filter by this column", "Distinct values"]);

      popover = await clickColumnHeader("Reviewer");
      expectHeaderIcons(popover);
      expectTexts(popover, [
        "Filter by this column",
        "Distribution",
        "Distinct values",
      ]);

      popover = await clickColumnHeader("Rating");
      expectHeaderIcons(popover);
      expectTexts(popover, [
        "Filter by this column",
        "Sum over time",
        "Distribution",
        "Sum",
        "Avg",
        "Distinct values",
      ]);
    });

    it("should display proper drills on cell click for query aggregated by category", async () => {
      await setup({
        card: createQuestionCard({
          query: {
            stages: [
              {
                source: { type: "table", id: REVIEWS_ID },
                aggregations: [{ type: "operator", operator: "count" }],
                breakouts: [{ type: "column", name: "REVIEWER" }],
                limit: 10,
              },
            ],
          },
        }),
        dataset: createDataset(
          [
            fieldColumn(REVIEWS.REVIEWER, { source: "breakout" }),
            countColumn(),
          ],
          [
            ["abbey", 3],
            ["abbey-heidenreich", 1],
            ["xavier", 2],
          ],
        ),
        settings: XRAY_SETTINGS,
      });

      let popover = await clickCell("abbey-heidenreich");
      expectTexts(popover, [
        "Is abbey-heidenreich",
        "Is not abbey-heidenreich",
      ]);

      popover = await clickCell("1");
      expectTexts(popover, [
        "See this Review",
        "Automatic insights…",
        ...NUMBER_FILTERS,
      ]);

      popover = await clickColumnHeader("Reviewer");
      expectHeaderIcons(popover);
      expectTexts(popover, ["Filter by this column"]);

      popover = await clickColumnHeader("Count");
      expectHeaderIcons(popover);
      expectTexts(popover, ["Filter by this column"]);
    });

    it("should display proper drills on cell click for query aggregated by date", async () => {
      await setup({
        card: createQuestionCard({
          query: {
            stages: [
              {
                source: { type: "table", id: REVIEWS_ID },
                aggregations: [{ type: "operator", operator: "count" }],
                breakouts: [
                  { type: "column", name: "CREATED_AT", unit: "month" },
                ],
                limit: 10,
              },
            ],
          },
        }),
        dataset: createDataset(
          [
            fieldColumn(REVIEWS.CREATED_AT, {
              source: "breakout",
              unit: "month",
              display_name: "Created At: Month",
              field_ref: [
                "field",
                REVIEWS.CREATED_AT,
                { "temporal-unit": "month" },
              ],
            }),
            countColumn(),
          ],
          [
            ["2026-05-01T00:00:00", 2],
            ["2026-06-01T00:00:00", 4],
            ["2026-07-01T00:00:00", 3],
          ],
        ),
        settings: XRAY_SETTINGS,
      });

      let popover = await clickCell("June 2026");
      expectTexts(popover, DATE_FILTERS);

      popover = await clickCell("4");
      expectTexts(popover, [
        "See this month by week",
        "Break out by…",
        "Automatic insights…",
        ...NUMBER_FILTERS,
      ]);

      expectTexts(screen.getByTestId("timeseries-chrome"), [
        "View",
        "All time",
        "by",
        "Month",
      ]);
    });

    it("should display proper drills on a datetime cell click when there is no value (metabase#44101)", async () => {
      const cols = [
        fieldColumn(ORDERS.ID),
        fieldColumn(ORDERS.TOTAL),
        fieldColumn(ORDERS.CREATED_AT),
      ];
      await setup({
        card: createQuestionCard({
          query: {
            stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 3 }],
          },
        }),
        dataset: createDataset(cols, [
          [1, 39.72, "2026-02-11T21:40:27"],
          [2, 117.03, null],
          [3, 52.72, "2027-09-06T14:18:36"],
        ]),
        settings: XRAY_SETTINGS,
      });
      const expectedBody = setupDrillRun(
        {
          "source-table": ORDERS_ID,
          filters: [["not-null", {}, ["field", {}, ORDERS.CREATED_AT]]],
        },
        createDataset(cols, [
          [1, 39.72, "2026-02-11T21:40:27"],
          [3, 52.72, "2027-09-06T14:18:36"],
        ]),
      );

      const popover = await clickCell("", { rowId: "2", column: "Created At" });
      expectTexts(popover, ["Filter by this date and time", "Is empty"]);
      await userEvent.click(within(popover).getByText("Not empty"));

      expect(
        await within(screen.getByTestId("qb-filters-panel")).findByText(
          "Created At is not empty",
        ),
      ).toBeInTheDocument();
      await waitForRun(expectedBody);
      expect(await screen.findByText("Showing 2 rows")).toBeInTheDocument();
      // the row without a date is gone, and the second row has a date
      expect(screen.queryByText("117.03")).not.toBeInTheDocument();
      expect(
        screen.getByText("September 6, 2027, 2:18 PM"),
      ).toBeInTheDocument();
    });

    it.each([
      { action: "Contains…", operator: "Contains" },
      { action: "Does not contain…", operator: "Does not contain" },
    ])(
      "should preselect the $operator operator of a string filter drill (metabase#58247)",
      async ({ action, operator }) => {
        await setup({
          card: REVIEWS_CARD,
          dataset: REVIEWS_DATASET,
          settings: XRAY_SETTINGS,
        });

        const popover = await clickCell(LONG_BODY);
        await userEvent.click(within(popover).getByText(action));

        const filterPicker = await screen.findByTestId("string-filter-picker");
        expect(
          within(filterPicker).getByRole("button", { name: "Filter operator" }),
        ).toHaveTextContent(operator);
      },
    );
  });

  describe("chart drills", () => {
    it.each(["line", "bar"] as const)(
      "should display proper drills on chart click for a %s chart",
      async (display) => {
        await setup({
          card: createQuestionCard({
            query: ORDERS_BY_MONTH_AND_CATEGORY_QUERY,
            display,
          }),
          dataset: ORDERS_BY_MONTH_AND_CATEGORY_DATASET,
          settings: XRAY_SETTINGS,
        });

        const legend = await screen.findByLabelText("Legend");
        await userEvent.click(within(legend).getByText("May 2025"));
        let popover = await screen.findByTestId("click-actions-view");
        expectTexts(popover, ["See these Orders", "Automatic insights…"]);
        await closeDrillPopover();

        // the May 2025 series at the Widget category
        await clickChartElement({ seriesIndex: 1, index: 3 });
        popover = await screen.findByTestId("click-actions-view");
        expectTexts(popover, [
          "See these Orders",
          "See this month by week",
          "Break out by…",
          "Automatic insights…",
          ...NUMBER_FILTERS,
        ]);

        expectTexts(screen.getByTestId("timeseries-chrome"), [
          "View",
          "All time",
          "by",
          "Month",
        ]);

        // the popover closes on Escape only when the focus is in it
        // eslint-disable-next-line testing-library/no-node-access -- the focused element has no role, so only the document knows it
        const focused = document.activeElement;
        expect(focused).toBeInstanceOf(HTMLElement);
        expect(screen.getByTestId("click-actions-popover")).toContainElement(
          focused instanceof HTMLElement ? focused : null,
        );
        await userEvent.keyboard("{Escape}");
        await waitFor(() =>
          expect(
            screen.queryByTestId("click-actions-view"),
          ).not.toBeInTheDocument(),
        );
      },
    );

    it("should display proper drills on map click for a query grouped by state", async () => {
      fetchMock.get("end:us-states.json", US_STATES_GEOJSON);
      await setup({
        card: createQuestionCard({
          query: {
            stages: [
              {
                source: { type: "table", id: PEOPLE_ID },
                aggregations: [{ type: "operator", operator: "count" }],
                breakouts: [{ type: "column", name: "STATE" }],
              },
            ],
          },
          display: "map",
        }),
        dataset: createDataset(
          [fieldColumn(PEOPLE.STATE, { source: "breakout" }), countColumn()],
          [
            ["CA", 10],
            ["TX", 20],
          ],
        ),
        settings: XRAY_SETTINGS,
      });

      const features = await screen.findAllByTestId("choropleth-feature");
      await userEvent.click(features[1]);

      const popover = await screen.findByTestId(
        "click-actions-popover-content-for-Count",
      );
      expectTexts(popover, [
        "See these People",
        "Zoom in: State",
        "Break out by…",
        "Automatic insights…",
        ...NUMBER_FILTERS,
      ]);
    });

    describe("pie chart", () => {
      const PIE_CARD = createQuestionCard({
        query: PRODUCTS_BY_CATEGORY_QUERY,
        display: "pie",
        visualizationSettings: {
          "pie.dimension": "CATEGORY",
          "pie.metric": "count",
          "pie.slice_threshold": 26,
        },
      });

      // the slices that are not folded into "Other", and the "Other" slice
      const isSlice = (element: ChartElement) =>
        element.type === "sector" || element.type === "path";
      const isOtherSlice = (element: ChartElement) =>
        isSlice(element) && String(element.style?.fill).startsWith("hsla");

      it("should only show the 'See these records' option for the 'Other' pie slice (metabase#5334)", async () => {
        await setup({
          card: PIE_CARD,
          dataset: PRODUCTS_BY_CATEGORY_DATASET,
          settings: XRAY_SETTINGS,
        });
        const instance = await getChartInstance();
        // Doohickey and Gizmo are under the threshold and fold into "Other"
        const slices = instance
          .getZr()
          .storage.getDisplayList()
          .filter((element) => isSlice(element) && element.style?.fill);
        expect(slices.length).toBe(3);
        const otherSlicePoint = getChartElementPoint(instance, isOtherSlice, 0);

        moveChartPointer(instance, otherSlicePoint, { click: false });
        await assertTooltip({
          header: "Category",
          rows: [
            { name: "Doohickey", value: "42" },
            { name: "Gizmo", value: "51" },
          ],
        });

        moveChartPointer(instance, otherSlicePoint, { click: true });
        const popover = await screen.findByTestId("click-actions-view");
        expect(
          within(popover).getByText("See these Products"),
        ).toBeInTheDocument();
        expect(within(popover).getAllByRole("button")).toHaveLength(1);
      });

      it("should show all drills for a pie slice that is not 'Other'", async () => {
        await setup({
          card: PIE_CARD,
          dataset: PRODUCTS_BY_CATEGORY_DATASET,
          settings: XRAY_SETTINGS,
        });
        const instance = await getChartInstance();
        const slicePoint = getChartElementPoint(
          instance,
          (element) =>
            isSlice(element) &&
            element.style?.fill !== undefined &&
            !isOtherSlice(element),
          0,
        );

        moveChartPointer(instance, slicePoint, { click: true });
        const popover = await screen.findByTestId("click-actions-view");
        expect(
          within(popover).getByText("See these Products"),
        ).toBeInTheDocument();
        expect(within(popover).getAllByRole("button").length).toBeGreaterThan(
          1,
        );
      });
    });

    it("should drill through an unsaved question to its underlying records", async () => {
      const { router } = await setup({
        card: createMockUnsavedCard({
          dataset_query: Lib.toJsQuery(
            Lib.createTestQuery(SAMPLE_PROVIDER, PRODUCTS_BY_CATEGORY_QUERY),
          ),
        }),
        dataset: PRODUCTS_BY_CATEGORY_DATASET,
        settings: XRAY_SETTINGS,
      });
      const productColumns = [
        fieldColumn(PRODUCTS.ID),
        fieldColumn(PRODUCTS.TITLE),
        fieldColumn(PRODUCTS.CATEGORY),
      ];
      const expectedBody = setupDrillRun(
        {
          "source-table": PRODUCTS_ID,
          filters: [["=", {}, ["field", {}, PRODUCTS.CATEGORY], "Widget"]],
        },
        createDataset(
          productColumns,
          Array.from({ length: 54 }, (_, index) => [
            index + 1,
            `Widget ${index + 1}`,
            "Widget",
          ]),
        ),
      );

      // the last bar, Widget
      await clickChartElement({ seriesIndex: 0, index: 3 });
      await userEvent.click(
        within(await screen.findByTestId("click-actions-view")).getByText(
          "See these Products",
        ),
      );

      expect(
        await within(screen.getByTestId("qb-filters-panel")).findByText(
          "Category is Widget",
        ),
      ).toBeInTheDocument();
      await waitForRun(expectedBody);
      expect(await screen.findByText("Showing 54 rows")).toBeInTheDocument();
      expect(router.location.pathname).toBe("/question");
      expect(router.location.hash).not.toBe("");
      const visualization = screen.getByTestId("visualization-root");
      await waitFor(() => expect(visualization).toHaveTextContent("Widget"));
      expect(visualization).not.toHaveTextContent("Gizmo");
      expect(visualization).not.toHaveTextContent("Doohickey");
    });

    it("should clear pivot settings when doing underlying records drill from a pivot table (metabase#12368)", async () => {
      await setup({
        card: createQuestionCard({
          query: {
            stages: [
              {
                source: { type: "table", id: PRODUCTS_ID },
                aggregations: [{ type: "operator", operator: "count" }],
                breakouts: [
                  { type: "column", name: "VENDOR" },
                  { type: "column", name: "CATEGORY" },
                ],
              },
            ],
          },
          visualizationSettings: {
            "table.pivot": true,
            "table.pivot_column": "CATEGORY",
            "table.cell_column": "count",
            column_settings: {
              [`["ref",["field",${PRODUCTS.VENDOR},null]]`]: {
                column_title: "Vendor2",
              },
            },
          },
        }),
        dataset: createDataset(
          [
            fieldColumn(PRODUCTS.VENDOR, { source: "breakout" }),
            fieldColumn(PRODUCTS.CATEGORY, { source: "breakout" }),
            countColumn(),
          ],
          [
            ["Alfreda Konopelski II Group", "Doohickey", 2],
            ["Alfreda Konopelski II Group", "Gizmo", 3],
            ["Barrows-Johns", "Gadget", 1],
          ],
        ),
        settings: XRAY_SETTINGS,
      });
      const productColumns = [
        fieldColumn(PRODUCTS.ID),
        fieldColumn(PRODUCTS.EAN),
        fieldColumn(PRODUCTS.TITLE),
        fieldColumn(PRODUCTS.CATEGORY),
        fieldColumn(PRODUCTS.VENDOR),
      ];
      const expectedBody = setupDrillRun(
        {
          "source-table": PRODUCTS_ID,
          filters: [
            ["=", {}, ["field", {}, PRODUCTS.VENDOR], "Barrows-Johns"],
            ["=", {}, ["field", {}, PRODUCTS.CATEGORY], "Gadget"],
          ],
        },
        createDataset(productColumns, [
          [
            7,
            "1144906750559",
            "Mediocre Wooden Bench",
            "Gadget",
            "Barrows-Johns",
          ],
        ]),
      );

      await clickCell("1");
      await userEvent.click(
        within(await screen.findByTestId("click-actions-view")).getByText(
          "See this Product",
        ),
      );

      // the pivot flag is cleared, but other settings are preserved
      expect(
        await screen.findByRole("columnheader", { name: "Ean" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("columnheader", { name: "Vendor2" }),
      ).toBeInTheDocument();
      await waitForRun(expectedBody);

      await userEvent.click(screen.getByTestId("viz-settings-button"));
      const sidebar = await screen.findByTestId("chartsettings-sidebar");
      expect(
        within(sidebar).getByRole("button", { name: "Add or remove columns" }),
      ).toBeInTheDocument();
      expect(
        within(sidebar).queryByText("Pivot column"),
      ).not.toBeInTheDocument();
      expect(
        within(sidebar).queryByText("Cell column"),
      ).not.toBeInTheDocument();
    });
  });

  describe("pivot drill", () => {
    const CATEGORY_COLUMN = joinedProductsColumn(PRODUCTS.CATEGORY, {
      source: "breakout",
    });
    const QUERY_WITH_JOIN: TestQuerySpec = {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [
            {
              source: { type: "table", id: PRODUCTS_ID },
              strategy: "left-join",
              alias: "Products",
            },
          ],
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [
            { type: "column", name: "CATEGORY", joinAlias: "Products" },
          ],
        },
      ],
    };
    const CATEGORY_DATASET = createDataset(
      [CATEGORY_COLUMN, countColumn()],
      [
        ["Doohickey", 3976],
        ["Gadget", 4939],
        ["Gizmo", 4784],
        ["Widget", 5061],
      ],
    );

    it.each([
      {
        name: "category",
        cellText: "4,939",
        category: "Gadget",
        menuItems: ["Category", "Vendor"],
        breakout: joinedProductsColumn(PRODUCTS.VENDOR, { source: "breakout" }),
        breakoutRef: ["field", { "join-alias": "Products" }, PRODUCTS.VENDOR],
        resultValue: "Barrows-Johns",
        resultText: "Barrows-Johns",
      },
      {
        name: "timeseries",
        cellText: "4,784",
        category: "Gizmo",
        menuItems: ["Time", "Products", "Created At"],
        // the backend buckets a breakout without a unit by day
        breakout: joinedProductsColumn(PRODUCTS.CREATED_AT, {
          source: "breakout",
          unit: "day",
          display_name: "Products → Created At: Day",
        }),
        breakoutRef: [
          "field",
          { "join-alias": "Products" },
          PRODUCTS.CREATED_AT,
        ],
        resultValue: "2025-07-31T00:00:00",
        resultText: "July 31, 2025",
      },
    ])(
      "should allow a $name pivot drill on a single-stage query (metabase#52236)",
      async ({
        cellText,
        category,
        menuItems,
        breakout,
        breakoutRef,
        resultValue,
        resultText,
      }) => {
        await setup({
          card: createQuestionCard({ query: QUERY_WITH_JOIN }),
          dataset: CATEGORY_DATASET,
          settings: XRAY_SETTINGS,
        });
        const expectedBody = setupDrillRun(
          {
            "source-table": ORDERS_ID,
            filters: [
              [
                "=",
                {},
                ["field", { "join-alias": "Products" }, PRODUCTS.CATEGORY],
                category,
              ],
            ],
            breakout: [breakoutRef],
          },
          createDataset([breakout, countColumn()], [[resultValue, 42]]),
        );

        const popover = await clickCell(cellText);
        await userEvent.click(within(popover).getByText("Break out by…"));
        for (const item of menuItems) {
          await userEvent.click(
            await within(
              await screen.findByTestId("click-actions-popover"),
            ).findByText(item),
          );
        }

        expect(
          await within(screen.getByTestId("qb-filters-panel")).findByText(
            `Products → Category is ${category}`,
          ),
        ).toBeInTheDocument();
        await waitForRun(expectedBody);
        expect(await screen.findByText(resultText)).toBeInTheDocument();
      },
    );
  });
});
