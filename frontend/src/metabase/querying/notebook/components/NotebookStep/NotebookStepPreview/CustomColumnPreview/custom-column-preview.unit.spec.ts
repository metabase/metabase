import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { TestNamedExpressionSpec } from "metabase-types/api";
import { createMockCard, createMockColumn } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { PREVIEW_ROWS_LIMIT } from "../constants";

import { getColumnPreviewData } from "./column-preview-data";
import {
  PREVIEW_CANDIDATE_ROW_LIMIT,
  getCustomColumnPreview,
} from "./custom-column-preview";

const SUBTOTAL_PLUS_TAX: TestNamedExpressionSpec = {
  name: "Subtotal plus tax",
  value: {
    type: "operator",
    operator: "+",
    args: [
      { type: "column", name: "SUBTOTAL" },
      { type: "column", name: "TAX" },
    ],
  },
};

const DOUBLE_SUBTOTAL_PLUS_TAX: TestNamedExpressionSpec = {
  name: "Double",
  value: {
    type: "operator",
    operator: "*",
    args: [
      { type: "column", name: "Subtotal plus tax" },
      { type: "literal", value: 2 },
    ],
  },
};

function getNames(
  query: Lib.Query,
  stageIndex: number,
  columns: Lib.ColumnMetadata[],
) {
  return columns.map(
    (column) => Lib.displayInfo(query, stageIndex, column).longDisplayName,
  );
}

function getPreview(query: Lib.Query, stageIndex: number) {
  return checkNotNull(getCustomColumnPreview(query, stageIndex));
}

describe("getCustomColumnPreview", () => {
  it("should return null for a stage without custom columns", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    });
    expect(getCustomColumnPreview(query, 0)).toBeNull();
  });

  it("should project the primary key, the inputs of custom columns that read other custom columns, and the custom columns", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [SUBTOTAL_PLUS_TAX, DOUBLE_SUBTOTAL_PLUS_TAX],
        },
      ],
    });

    const preview = getPreview(query, 0);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Subtotal",
      "Tax",
    ]);
    expect(getNames(preview.query, 0, preview.calculatedColumns)).toEqual([
      "Subtotal plus tax",
      "Double",
    ]);
    expect(
      getNames(preview.query, 0, Lib.returnedColumns(preview.query, 0)),
    ).toEqual(["ID", "Subtotal", "Tax", "Subtotal plus tax", "Double"]);
    expect(Lib.currentLimit(preview.query, 0)).toBe(
      PREVIEW_CANDIDATE_ROW_LIMIT,
    );
  });

  it("should keep the earlier stages with their filters, and have no primary key after a summary", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 100 },
              ],
            },
          ],
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
        },
        {
          expressions: [
            {
              name: "Double count",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "count" },
                  { type: "literal", value: 2 },
                ],
              },
            },
            {
              name: "Double count plus one",
              value: {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "Double count" },
                  { type: "literal", value: 1 },
                ],
              },
            },
          ],
        },
      ],
    });

    const preview = getPreview(query, 1);

    expect(Lib.filters(preview.query, 0)).toHaveLength(1);
    expect(Lib.aggregations(preview.query, 0)).toHaveLength(1);
    expect(getNames(preview.query, 1, preview.inputColumns)).toEqual(["Count"]);
    expect(getNames(preview.query, 1, preview.calculatedColumns)).toEqual([
      "Double count",
      "Double count plus one",
    ]);
  });

  it("should keep only the inputs from explicit and implicit joins", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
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
          expressions: [
            {
              name: "Margin",
              value: {
                type: "operator",
                operator: "-",
                args: [
                  { type: "column", name: "SUBTOTAL" },
                  { type: "column", name: "PRICE", joinAlias: "Products" },
                ],
              },
            },
            {
              name: "State",
              value: {
                type: "operator",
                operator: "upper",
                args: [
                  {
                    type: "column",
                    name: "STATE",
                    sourceFieldId: ORDERS.USER_ID,
                  },
                ],
              },
            },
          ],
        },
      ],
    });

    const preview = getPreview(query, 0);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Subtotal",
      "Products → Price",
      "User → State",
    ]);
    expect(
      getNames(preview.query, 0, Lib.returnedColumns(preview.query, 0)),
    ).toEqual([
      "ID",
      "Subtotal",
      "User → State",
      "Margin",
      "State",
      "Products → Price",
    ]);
  });
});

describe("getCustomColumnPreview with saved question joins", () => {
  const COUNT_BY_CATEGORY = createMockCard({
    id: 401,
    database_id: SAMPLE_DB_ID,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: PRODUCTS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "CATEGORY" }],
        },
      ],
    }),
  });
  const provider = createMetadataProvider({
    metadata: createMockMetadata({
      databases: [createSampleDatabase()],
      questions: [COUNT_BY_CATEGORY],
    }),
  });

  it("should keep a joined input only in the join that it comes from", () => {
    const joinOn = (alias: string) => ({
      source: { type: "card" as const, id: COUNT_BY_CATEGORY.id },
      strategy: "left-join" as const,
      alias,
      conditions: [
        {
          operator: "=" as const,
          left: { type: "column" as const, name: "CATEGORY" },
          right: { type: "column" as const, name: "CATEGORY" },
        },
      ],
    });
    const query = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: PRODUCTS_ID },
          joins: [joinOn("First"), joinOn("Second")],
          expressions: [
            {
              name: "Double count",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "count", joinAlias: "First" },
                  { type: "literal", value: 2 },
                ],
              },
            },
          ],
        },
      ],
    });

    const preview = getPreview(query, 0);

    expect(Lib.joins(preview.query, 0).map(Lib.joinFields)).toEqual([
      [expect.anything()],
      "none",
    ]);
  });

  it("should keep the same column of two joins as two inputs, and a repeated column as one", () => {
    const joinOn = (alias: string) => ({
      source: { type: "card" as const, id: COUNT_BY_CATEGORY.id },
      strategy: "left-join" as const,
      alias,
      conditions: [
        {
          operator: "=" as const,
          left: { type: "column" as const, name: "CATEGORY" },
          right: { type: "column" as const, name: "CATEGORY" },
        },
      ],
    });
    const count = (joinAlias: string) => ({
      type: "column" as const,
      name: "count",
      joinAlias,
    });
    const query = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: PRODUCTS_ID },
          joins: [joinOn("First"), joinOn("Second")],
          expressions: [
            {
              name: "Share",
              value: {
                type: "operator",
                operator: "/",
                args: [count("First"), count("Second")],
              },
            },
            {
              name: "Double first count",
              value: {
                type: "operator",
                operator: "+",
                args: [count("First"), count("First")],
              },
            },
          ],
        },
      ],
    });

    const preview = getPreview(query, 0);

    expect(getNames(query, 0, preview.inputColumns)).toEqual([
      "ID",
      "First → Count",
      "Second → Count",
    ]);
    expect(Lib.joins(preview.query, 0).map(Lib.joinFields)).toEqual([
      [expect.anything()],
      [expect.anything()],
    ]);
  });
});

describe("getColumnPreviewData", () => {
  it("should order the result columns as inputs then calculated columns, drop other columns, and show a sample of the rows", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [SUBTOTAL_PLUS_TAX],
        },
      ],
    });
    const preview = getPreview(query, 0);
    const cols = [
      createMockColumn({
        name: "Subtotal plus tax",
        display_name: "Subtotal plus tax",
        field_ref: ["expression", "Subtotal plus tax"],
        source: "fields",
      }),
      createMockColumn({
        id: ORDERS.TAX,
        name: "TAX",
        display_name: "Tax",
        field_ref: ["field", ORDERS.TAX, null],
        source: "fields",
      }),
      createMockColumn({
        id: ORDERS.TOTAL,
        name: "TOTAL",
        display_name: "Total",
        field_ref: ["field", ORDERS.TOTAL, null],
        source: "fields",
      }),
      createMockColumn({
        id: ORDERS.ID,
        name: "ID",
        display_name: "ID",
        field_ref: ["field", ORDERS.ID, null],
        source: "fields",
      }),
      createMockColumn({
        id: ORDERS.SUBTOTAL,
        name: "SUBTOTAL",
        display_name: "Subtotal",
        field_ref: ["field", ORDERS.SUBTOTAL, null],
        source: "fields",
      }),
    ];
    const rows = Array.from({ length: 25 }, (_, index) => [
      index + 3,
      2,
      100,
      index,
      index + 1,
    ]);

    const data = checkNotNull(getColumnPreviewData(preview, cols, rows));

    expect(data.cols.map((col) => col.display_name)).toEqual([
      "ID",
      "Subtotal",
      "Tax",
      "Subtotal plus tax",
    ]);
    expect(data.calculatedStart).toBe(3);
    expect(data.rows).toHaveLength(PREVIEW_ROWS_LIMIT);
    expect(data.rows[0]).toEqual([0, 1, 2, 3]);
  });

  it("should not show a result whose calculated column can't be matched, also for a ref that the stage can't resolve", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [SUBTOTAL_PLUS_TAX],
        },
      ],
    });
    const cols = [
      createMockColumn({
        id: ORDERS.SUBTOTAL,
        name: "SUBTOTAL",
        display_name: "Subtotal",
        field_ref: ["field", ORDERS.SUBTOTAL, null],
        source: "fields",
      }),
      createMockColumn({
        name: "count",
        display_name: "Count",
        field_ref: ["aggregation", 0],
        source: "aggregation",
      }),
    ];

    expect(
      getColumnPreviewData(getPreview(query, 0), cols, [[1, 2]]),
    ).toBeNull();
  });

  it("should sample rows that show different calculated values when the first rows all show one", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [SUBTOTAL_PLUS_TAX, DOUBLE_SUBTOTAL_PLUS_TAX],
        },
      ],
    });
    const preview = getPreview(query, 0);
    const cols = [
      createMockColumn({
        id: ORDERS.ID,
        name: "ID",
        display_name: "ID",
        field_ref: ["field", ORDERS.ID, null],
        source: "fields",
      }),
      createMockColumn({
        name: "Subtotal plus tax",
        display_name: "Subtotal plus tax",
        field_ref: ["expression", "Subtotal plus tax"],
        source: "fields",
      }),
      createMockColumn({
        name: "Double",
        display_name: "Double",
        field_ref: ["expression", "Double"],
        source: "fields",
      }),
    ];
    // the first 150 rows give one outcome, the last 50 give three others
    const rows = Array.from({ length: 200 }, (_, index) => {
      const outcome = index < 150 ? 0 : (index % 3) + 1;
      return [index + 1, outcome, outcome * 2];
    });

    const data = checkNotNull(getColumnPreviewData(preview, cols, rows));
    const outcomes = new Set(data.rows.map((row) => row[data.calculatedStart]));

    expect(data.rows.length).toBeLessThanOrEqual(PREVIEW_ROWS_LIMIT);
    expect(outcomes).toEqual(new Set([0, 1, 2, 3]));
    expect(getColumnPreviewData(preview, cols, rows)?.rows).toEqual(data.rows);
  });
});
