import { createMockMetadata } from "__support__/metadata";
import {
  type ExpressionPartsPrinter,
  loadExpressionPartsPrinter,
} from "metabase/querying/expressions";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_METADATA,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  DatasetColumn,
  RowValues,
  TestAggregationSpec,
  TestBreakoutSpec,
  TestExpressionSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  createOrdersSubtotalField,
  createOrdersTable,
  createOrdersTotalField,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import { getColumnPreviewData } from "./column-preview-data";
import { getLoadedContent } from "./preview-content";
import { getSummaryPreview } from "./summary-preview";

const SUM_OF_TOTAL: TestExpressionSpec = {
  type: "operator",
  operator: "sum",
  args: [{ type: "column", name: "TOTAL" }],
};

const COUNT: TestExpressionSpec = { type: "operator", operator: "count" };

const AVERAGE_ORDER: TestExpressionSpec = {
  type: "operator",
  operator: "/",
  args: [SUM_OF_TOTAL, COUNT],
};

const BY_MONTH: TestBreakoutSpec = {
  type: "column",
  name: "CREATED_AT",
  unit: "month",
};

const BY_YEAR: TestBreakoutSpec = {
  type: "column",
  name: "CREATED_AT",
  unit: "year",
};

const PRODUCT_ID_COLUMN = createMockColumn({
  id: ORDERS.PRODUCT_ID,
  name: "PRODUCT_ID",
  display_name: "Product ID",
  field_ref: ["field", ORDERS.PRODUCT_ID, null],
  source: "breakout",
});

let printExpressionParts: ExpressionPartsPrinter;

beforeAll(async () => {
  printExpressionParts = await loadExpressionPartsPrinter();
});

function createOrdersQuery(
  aggregations: TestAggregationSpec[],
  breakouts: TestBreakoutSpec[] = [],
) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      { source: { type: "table", id: ORDERS_ID }, aggregations, breakouts },
    ],
  });
}

function getPreview(query: Lib.Query, stageIndex = 0) {
  return checkNotNull(
    getSummaryPreview(query, stageIndex, printExpressionParts),
  );
}

function getNames(
  query: Lib.Query,
  stageIndex: number,
  columns: Lib.ColumnMetadata[],
) {
  return columns.map(
    (column) => Lib.displayInfo(query, stageIndex, column).displayName,
  );
}

/** The headers of the preview: the titles of the aggregations inside summaries, else the names. */
function getPreviewNames(query: Lib.Query, stageIndex = 0) {
  const preview = getPreview(query, stageIndex);
  const getHeaders = (columns: Lib.ColumnMetadata[]) =>
    columns.map(
      (column) =>
        preview.columnTitles?.get(column) ??
        Lib.displayInfo(preview.query, stageIndex, column).displayName,
    );
  return {
    inputs: getHeaders(preview.inputColumns),
    calculated: getHeaders(preview.calculatedColumns),
  };
}

describe("getSummaryPreview", () => {
  it("should return null for a stage without summaries, also with groupings", () => {
    expect(
      getSummaryPreview(createOrdersQuery([]), 0, printExpressionParts),
    ).toBeNull();
    expect(
      getSummaryPreview(
        createOrdersQuery([], [BY_MONTH]),
        0,
        printExpressionParts,
      ),
    ).toBeNull();
  });

  it("should show the groupings and the aggregations inside a summary, titled by their formula, before the summary, for 10 groups", () => {
    const query = createOrdersQuery([AVERAGE_ORDER], [BY_MONTH]);
    const preview = getPreview(query);

    expect(getPreviewNames(query)).toEqual({
      inputs: ["Created At: Month", "Sum([Total])", "Count()"],
      calculated: ["Sum of Total ÷ Count"],
    });
    expect(
      getNames(preview.query, 0, Lib.returnedColumns(preview.query, 0)),
    ).toEqual([
      "Created At: Month",
      "Sum of Total ÷ Count",
      "Sum of Total",
      "Count",
    ]);
    expect(Lib.currentLimit(preview.query, 0)).toBe(PREVIEW_ROWS_LIMIT);
  });

  it("should keep the summary's name, leave the aggregations inside it unnamed and title them by their formula", () => {
    const query = createOrdersQuery([
      {
        name: "Rate",
        value: {
          type: "operator",
          operator: "/",
          args: [
            {
              type: "operator",
              operator: "sum",
              args: [
                {
                  type: "operator",
                  operator: "*",
                  args: [
                    { type: "column", name: "TOTAL" },
                    { type: "literal", value: 1.5 },
                  ],
                },
              ],
            },
            COUNT,
          ],
        },
      },
    ]);
    const preview = getPreview(query);
    const [summary, ...parts] = Lib.aggregations(preview.query, 0);

    expect(Lib.displayInfo(preview.query, 0, summary)).toMatchObject({
      displayName: "Rate",
      isNamed: true,
    });
    expect(
      parts.map(
        (part) => Lib.displayInfo(preview.query, 0, part).isNamed === true,
      ),
    ).toEqual([false, false]);
    expect(
      preview.inputColumns.map(
        (column) => Lib.displayInfo(preview.query, 0, column).name,
      ),
    ).toEqual(["sum", "count"]);
    expect(getPreviewNames(query).inputs).toEqual([
      "Sum([Total] * 1.5)",
      "Count()",
    ]);
  });

  it("should keep aggregations of the same column from different joins apart", () => {
    const sumOfPrice = (joinAlias: string): TestExpressionSpec => ({
      type: "operator",
      operator: "sum",
      args: [{ type: "column", name: "PRICE", joinAlias }],
    });
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [
            {
              source: { type: "table", id: PRODUCTS_ID },
              strategy: "left-join",
              alias: "P1",
            },
            {
              source: { type: "table", id: PRODUCTS_ID },
              strategy: "left-join",
              alias: "P2",
            },
          ],
          aggregations: [
            {
              type: "operator",
              operator: "-",
              args: [sumOfPrice("P1"), sumOfPrice("P2")],
            },
            {
              type: "operator",
              operator: "*",
              args: [sumOfPrice("P1"), { type: "literal", value: 2 }],
            },
          ],
        },
      ],
    });

    expect(getPreviewNames(query).inputs).toEqual([
      "Sum([P1 → Price])",
      "Sum([P2 → Price])",
    ]);
  });

  it("should keep aggregations of different columns with the same name apart, and number their titles", () => {
    const fields = [
      createOrdersSubtotalField({ display_name: "Amount" }),
      createOrdersTotalField({ display_name: "Amount" }),
    ];
    const provider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [
          createSampleDatabase({ tables: [createOrdersTable({ fields })] }),
        ],
      }),
    });
    const query = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            {
              type: "operator",
              operator: "-",
              args: [
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "SUBTOTAL" }],
                },
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
              ],
            },
          ],
        },
      ],
    });

    expect(getPreviewNames(query).inputs).toEqual([
      "Sum([Amount])",
      "Sum([Amount]) (2)",
    ]);
    expect(Lib.aggregations(getPreview(query).query, 0)).toHaveLength(3);
  });

  it("should show the aggregations inside a summary without groupings", () => {
    expect(getPreviewNames(createOrdersQuery([AVERAGE_ORDER]))).toEqual({
      inputs: ["Sum([Total])", "Count()"],
      calculated: ["Sum of Total ÷ Count"],
    });
  });

  it("should show only the groupings before summaries that are single aggregations", () => {
    const query = createOrdersQuery(
      [
        COUNT,
        {
          type: "operator",
          operator: "sum",
          args: [
            {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 2 },
              ],
            },
          ],
        },
      ],
      [BY_MONTH],
    );
    const preview = getPreview(query);

    expect(getPreviewNames(query)).toEqual({
      inputs: ["Created At: Month"],
      calculated: ["Count", "Sum of Total × 2"],
    });
    expect(Lib.aggregations(preview.query, 0)).toHaveLength(2);
  });

  it("should find the aggregations inside nested expressions, show each formula once, and keep a summary that is also one of them", () => {
    const query = createOrdersQuery(
      [
        {
          type: "operator",
          operator: "/",
          args: [
            {
              type: "operator",
              operator: "-",
              args: [
                SUM_OF_TOTAL,
                {
                  type: "operator",
                  operator: "min",
                  args: [{ type: "column", name: "TOTAL" }],
                },
              ],
            },
            COUNT,
          ],
        },
        {
          type: "operator",
          operator: "*",
          args: [COUNT, { type: "literal", value: 2 }],
        },
        COUNT,
      ],
      [BY_MONTH],
    );

    expect(getPreviewNames(query)).toEqual({
      inputs: ["Created At: Month", "Sum([Total])", "Min([Total])", "Count()"],
      calculated: [
        "(Sum of Total - Min of Total) ÷ Count",
        "Count × 2",
        "Count",
      ],
    });
  });

  it("should keep the earlier stages and their filters", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "SUBTOTAL" },
                { type: "literal", value: 50 },
              ],
            },
          ],
          aggregations: [COUNT],
          breakouts: [BY_MONTH, { type: "column", name: "PRODUCT_ID" }],
        },
        {
          aggregations: [
            {
              type: "operator",
              operator: "/",
              args: [
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "count" }],
                },
                COUNT,
              ],
            },
          ],
          breakouts: [{ type: "column", name: "CREATED_AT", unit: "year" }],
        },
      ],
    });
    const preview = getPreview(query, 1);

    expect(getPreviewNames(query, 1)).toEqual({
      inputs: ["Created At: Year", "Sum([Count])", "Count()"],
      calculated: ["Sum of Count ÷ Count"],
    });
    expect(Lib.stageCount(preview.query)).toBe(2);
    expect(Lib.filters(preview.query, 0)).toHaveLength(1);
    expect(Lib.breakouts(preview.query, 0)).toHaveLength(2);
  });

  it("should not split a summary that is a single aggregation with a custom name", () => {
    const query = createOrdersQuery(
      [{ name: "Revenue", value: SUM_OF_TOTAL }],
      [BY_MONTH],
    );

    expect(getPreviewNames(query)).toEqual({
      inputs: ["Created At: Month"],
      calculated: ["Revenue"],
    });
  });
});

describe("getColumnPreviewData with a summary preview", () => {
  function createBreakoutColumn(unit: "month" | "year") {
    return createMockColumn({
      id: ORDERS.CREATED_AT,
      name: "CREATED_AT",
      display_name: `Created At: ${unit === "month" ? "Month" : "Year"}`,
      base_type: "type/DateTime",
      unit,
      field_ref: ["field", ORDERS.CREATED_AT, { "temporal-unit": unit }],
      source: "breakout",
    });
  }

  function createAggregationColumn(index: number, displayName: string) {
    return createMockColumn({
      name: `aggregation_${index}`,
      display_name: displayName,
      base_type: "type/Float",
      field_ref: ["aggregation", index],
      source: "aggregation",
    });
  }

  it("should map the result columns by their clause, also when two of them have the same name or two groupings use the same column", () => {
    const query = createOrdersQuery(
      [{ name: "Count()", value: SUM_OF_TOTAL }, AVERAGE_ORDER],
      [BY_MONTH, BY_YEAR],
    );
    const preview = getPreview(query);
    // the result has the groupings, then the summaries and the aggregations inside them
    // in the order of the preview query
    const cols = [
      createBreakoutColumn("month"),
      createBreakoutColumn("year"),
      createAggregationColumn(0, "Count()"),
      createAggregationColumn(1, "Sum of Total ÷ Count"),
      createAggregationColumn(2, "Sum of Total"),
      createAggregationColumn(3, "Count"),
    ];
    const rows = [
      ["2025-04-01", "2025-01-01", 52.76, 52.76, 52.75, 1],
      ["2025-05-01", "2025-01-01", 1265.72, 66.62, 1265.71, 19],
    ];

    expect(getPreviewNames(query)).toEqual({
      inputs: [
        "Created At: Month",
        "Created At: Year",
        "Sum([Total])",
        "Count()",
      ],
      calculated: ["Count()", "Sum of Total ÷ Count"],
    });
    const data = checkNotNull(getColumnPreviewData(preview, cols, rows));
    expect(data.cols.map((col) => col.name)).toEqual([
      "CREATED_AT",
      "CREATED_AT",
      "aggregation_2",
      "aggregation_3",
      "aggregation_0",
      "aggregation_1",
    ]);
    expect(data.cols.slice(0, 2).map((col) => col.unit)).toEqual([
      "month",
      "year",
    ]);
    expect(data.cols.map((col) => col.display_name)).toEqual([
      "Created At: Month",
      "Created At: Year",
      "Sum([Total])",
      "Count()",
      "Count()",
      "Sum of Total ÷ Count",
    ]);
    expect(data.calculatedStart).toBe(4);
    expect(data.rows).toEqual([
      ["2025-04-01", "2025-01-01", 52.75, 1, 52.76, 52.76],
      ["2025-05-01", "2025-01-01", 1265.71, 19, 1265.72, 66.62],
    ]);
  });

  it("should show a summary without groupings or parts as one row without a divider", () => {
    const query = createOrdersQuery([COUNT]);
    const data = checkNotNull(
      getColumnPreviewData(
        getPreview(query),
        [createAggregationColumn(0, "Count")],
        [[18760]],
      ),
    );

    expect(data.calculatedStart).toBe(0);
    expect(data.rows).toEqual([[18760]]);
  });

  it("should not show a summary result that misses a grouping or has short rows, and ignore extra columns", () => {
    const preview = getPreview(
      createOrdersQuery([COUNT], [{ type: "column", name: "PRODUCT_ID" }]),
    );
    const count = createAggregationColumn(0, "Count");
    const extra = createMockColumn({
      name: "EXTRA",
      display_name: "Extra",
      field_ref: ["field", "EXTRA", { "base-type": "type/Text" }],
    });

    expect(getColumnPreviewData(preview, [count], [[31], [40]])).toBeNull();
    expect(
      getColumnPreviewData(preview, [PRODUCT_ID_COLUMN, count], [[12]]),
    ).toBeNull();
    expect(
      getColumnPreviewData(
        preview,
        [PRODUCT_ID_COLUMN, count, extra],
        [[12, null, "x"]],
      )?.rows,
    ).toEqual([[12, null]]);
  });
});

describe("getLoadedContent with a summary preview", () => {
  const productId = { ...PRODUCT_ID_COLUMN, remapped_to: "TITLE" };
  const count = createMockColumn({
    name: "count",
    display_name: "Count",
    field_ref: ["aggregation", 0],
    source: "aggregation",
  });
  const title = createMockColumn({
    name: "TITLE",
    display_name: "Product → Title",
    field_ref: ["field", "TITLE", { "base-type": "type/Text" }],
    remapped_from: "PRODUCT_ID",
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  function getContent(cols: DatasetColumn[], rows: RowValues[]) {
    const preview = getPreview(
      createOrdersQuery([COUNT], [{ type: "column", name: "PRODUCT_ID" }]),
    );
    return getLoadedContent(
      preview,
      new Question(createMockCard(), SAMPLE_METADATA),
      createMockDataset({ data: { cols, rows } }),
      undefined,
    );
  }

  it("should not shift the values of a summary when a remapped value is orphaned, missing or extra", () => {
    // the remapping helper warns about the orphaned value
    jest.spyOn(console, "warn").mockImplementation(() => undefined);
    const orphan = { ...title, remapped_from: "ABSENT" };

    expect(
      getContent([orphan, productId, count], [["Blue widget", 12, 31]]),
    ).toMatchObject({ type: "error", isRetryable: false });
    expect(getContent([productId, count, title], [[12, 31]])).toMatchObject({
      type: "error",
      isRetryable: false,
    });
    expect(
      getContent([productId, count, title], [[12, 31, "Blue widget", "x"]]),
    ).toMatchObject({ type: "error", isRetryable: false });

    const content = getContent(
      [title, count, productId],
      [["Blue widget", 31, 12]],
    );
    expect(content?.type).toBe("table");
    const data = content?.type === "table" ? content.series[0].data : null;
    expect(data?.rows).toEqual([[12, 31]]);
    expect(data?.cols.map((col) => col.name)).toEqual(["PRODUCT_ID", "count"]);
    const [productIdCol] = data?.cols ?? [];
    expect(
      productIdCol && "remapping" in productIdCol
        ? productIdCol.remapping?.get(12)
        : undefined,
    ).toBe("Blue widget");
  });
});
