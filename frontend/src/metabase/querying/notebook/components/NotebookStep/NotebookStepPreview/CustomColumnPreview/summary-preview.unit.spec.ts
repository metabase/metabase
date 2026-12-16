import {
  type ExpressionPartsPrinter,
  loadExpressionPartsPrinter,
} from "metabase/querying/expressions";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  TestAggregationSpec,
  TestBreakoutSpec,
  TestExpressionSpec,
} from "metabase-types/api";
import { createMockColumn } from "metabase-types/api/mocks";
import { ORDERS, ORDERS_ID } from "metabase-types/api/mocks/presets";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import { getColumnPreviewData } from "./column-preview-data";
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

function getPreviewNames(query: Lib.Query, stageIndex = 0) {
  const preview = getPreview(query, stageIndex);
  return {
    inputs: getNames(preview.query, stageIndex, preview.inputColumns),
    calculated: getNames(preview.query, stageIndex, preview.calculatedColumns),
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

  it("should show the groupings and the aggregations inside a summary, named by their formula, before the summary, for 10 groups", () => {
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
      "Sum([Total])",
      "Count()",
    ]);
    expect(Lib.currentLimit(preview.query, 0)).toBe(PREVIEW_ROWS_LIMIT);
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
      createAggregationColumn(2, "Sum([Total])"),
      createAggregationColumn(3, "Count()"),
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
});
