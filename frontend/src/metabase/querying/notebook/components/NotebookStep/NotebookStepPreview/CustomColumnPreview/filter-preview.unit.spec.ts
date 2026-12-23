import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  DatasetColumn,
  DatasetQuery,
  RowValues,
  TestFilterSpec,
  TestNamedExpressionSpec,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockDatasetData,
  createMockSegment,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import {
  FILTER_PREVIEW_CANDIDATE_ROW_LIMIT,
  getFilterPreview,
} from "./filter-preview";
import { getFilterPreviewData } from "./filter-preview-data";
import type { FilterPreviewSpec } from "./types";

const DISCOUNT_IS_POSITIVE: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "DISCOUNT" },
    { type: "literal", value: 0 },
  ],
};

const TOTAL_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 100 },
  ],
};

const NET: TestNamedExpressionSpec = {
  name: "Net",
  value: {
    type: "operator",
    operator: "-",
    args: [
      { type: "column", name: "TOTAL" },
      { type: "column", name: "TAX" },
    ],
  },
};

const TAX_TIMES_ONE: TestNamedExpressionSpec["value"] = {
  type: "operator",
  operator: "*",
  args: [
    { type: "column", name: "TAX" },
    { type: "literal", value: 1 },
  ],
};

function createOrdersQuery(
  filters: TestFilterSpec[],
  expressions: TestNamedExpressionSpec[] = [],
) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      { source: { type: "table", id: ORDERS_ID }, expressions, filters },
    ],
  });
}

function getPreview(query: Lib.Query, stageIndex = 0) {
  return checkNotNull(getFilterPreview(query, stageIndex));
}

function getNames(
  query: Lib.Query,
  stageIndex: number,
  columns: Lib.ColumnMetadata[],
) {
  return columns.map(
    (column) => Lib.displayInfo(query, stageIndex, column).longDisplayName,
  );
}

/** Joins Products where its ID equals a column of the query, which can be a custom column. */
function joinProductsOn(query: Lib.Query, columnName: string) {
  const products = checkNotNull(Lib.tableOrCardMetadata(query, PRODUCTS_ID));
  const findColumn = (columns: Lib.ColumnMetadata[], name: string) =>
    checkNotNull(
      columns.find(
        (column) => Lib.displayInfo(query, 0, column).displayName === name,
      ),
    );
  const condition = Lib.joinConditionClause(
    "=",
    findColumn(Lib.joinConditionLHSColumns(query, 0, products), columnName),
    findColumn(Lib.joinConditionRHSColumns(query, 0, products), "ID"),
  );
  const [strategy] = Lib.availableJoinStrategies(query, 0);
  return Lib.join(query, 0, Lib.joinClause(products, [condition], strategy));
}

function isDatasetQuery(value: unknown): value is DatasetQuery {
  return isObject(value) && "database" in value;
}

function getOutcomeTitles(preview: FilterPreviewSpec) {
  return preview.calculatedColumns.map((column) =>
    preview.columnTitles?.get(column),
  );
}

function getFilterNames(query: Lib.Query, stageIndex = 0) {
  return Lib.filters(query, stageIndex).map(
    (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
  );
}

/** Filters Orders by Created At in the bucket with the short name `bucketName`. */
function filterByCreatedAt(
  query: Lib.Query,
  bucketName: string,
  operator: "=" | "!=",
  value: string,
) {
  const createdAt = checkNotNull(
    Lib.filterableColumns(query, 0).find(
      (column) => Lib.displayInfo(query, 0, column).name === "CREATED_AT",
    ),
  );
  const bucket = checkNotNull(
    Lib.availableTemporalBuckets(query, 0, createdAt).find(
      (bucket) => Lib.displayInfo(query, 0, bucket).shortName === bucketName,
    ),
  );
  return Lib.filter(
    query,
    0,
    Lib.expressionClause(operator, [
      Lib.withTemporalBucket(createdAt, bucket),
      value,
    ]),
  );
}

describe("getFilterPreview", () => {
  it("should return null for a stage without filters", () => {
    expect(getFilterPreview(createOrdersQuery([]), 0)).toBeNull();
  });

  it("should keep the stage's filters for the matching rows, and the rows where a filter is false or empty for the excluded rows", () => {
    const query = createOrdersQuery([DISCOUNT_IS_POSITIVE, TOTAL_ABOVE_100]);

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Discount",
      "Total",
    ]);
    expect(getOutcomeTitles(preview)).toEqual([
      "Discount is greater than 0",
      "Total is greater than 100",
    ]);
    expect(
      getNames(preview.query, 0, Lib.returnedColumns(preview.query, 0)),
    ).toEqual([
      "ID",
      "Discount",
      "Total",
      "filter_outcome_1",
      "filter_outcome_2",
    ]);
    expect(getFilterNames(preview.query)).toEqual([
      "Discount is greater than 0",
      "Total is greater than 100",
    ]);

    const [excludedFilter] = Lib.filters(preview.excludedQuery, 0);
    expect(Lib.filters(preview.excludedQuery, 0)).toHaveLength(1);
    const excludedParts = Lib.expressionParts(
      preview.excludedQuery,
      0,
      excludedFilter,
    );
    expect(excludedParts).toMatchObject({
      operator: "or",
      args: [
        { operator: "=", args: [expect.anything(), false] },
        { operator: "is-null", args: [expect.anything()] },
        { operator: "=", args: [expect.anything(), false] },
        { operator: "is-null", args: [expect.anything()] },
      ],
    });
    expect(
      excludedParts.args.map((comparison) => {
        const [column] = Lib.isExpressionParts(comparison)
          ? comparison.args
          : [];
        return Lib.isColumnMetadata(column)
          ? Lib.displayInfo(preview.excludedQuery, 0, column).displayName
          : null;
      }),
    ).toEqual([
      "filter_outcome_1",
      "filter_outcome_1",
      "filter_outcome_2",
      "filter_outcome_2",
    ]);
    expect(Lib.currentLimit(preview.query, 0)).toBe(
      FILTER_PREVIEW_CANDIDATE_ROW_LIMIT,
    );
    expect(Lib.currentLimit(preview.excludedQuery, 0)).toBe(
      FILTER_PREVIEW_CANDIDATE_ROW_LIMIT,
    );
  });

  it("should give the outcome columns plain names that don't clash with the stage's custom columns", () => {
    const query = createOrdersQuery(
      [
        {
          type: "operator",
          operator: ">",
          args: [
            { type: "column", name: "filter_outcome_1" },
            { type: "literal", value: 1.5 },
          ],
        },
      ],
      [{ name: "filter_outcome_1", value: TAX_TIMES_ONE }],
    );

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.calculatedColumns)).toEqual([
      "filter_outcome_1_2",
    ]);
    expect(getOutcomeTitles(preview)).toEqual([
      "filter_outcome_1 is greater than 1.5",
    ]);
  });

  it("should keep the earlier stages and drop the clauses after the filters", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [TOTAL_ABOVE_100],
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
        },
        {
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "count" },
                { type: "literal", value: 10 },
              ],
            },
          ],
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    });
    const stepQuery = Lib.previewQuery(query, 1, "filters", null);

    const preview = getPreview(checkNotNull(stepQuery), 1);

    for (const previewQuery of [preview.query, preview.excludedQuery]) {
      expect(getFilterNames(previewQuery, 0)).toEqual([
        "Total is greater than 100",
      ]);
      expect(Lib.aggregations(previewQuery, 0)).toHaveLength(1);
      expect(Lib.aggregations(previewQuery, 1)).toHaveLength(0);
    }
    expect(getNames(preview.query, 1, preview.inputColumns)).toEqual(["Count"]);
  });

  // A saved legacy query has literals typed only by an effective type, which the parts of
  // a filter leave out
  it.each([
    ["an integer", [">", ["field", ORDERS.TOTAL, null], ["value", 100, null]]],
    ["a boolean", ["=", ["value", false, null], false]],
  ])(
    "should return null for a filter with %s literal of an explicit type",
    (_, filter) => {
      const legacyQuery: unknown = {
        database: SAMPLE_DB_ID,
        type: "query",
        query: { "source-table": ORDERS_ID, filter },
      };
      expect(isDatasetQuery(legacyQuery)).toBe(true);
      const query = isDatasetQuery(legacyQuery)
        ? Lib.fromJsQuery(SAMPLE_PROVIDER, legacyQuery)
        : null;

      expect(query && Lib.filters(query, 0)).toHaveLength(1);
      expect(query && getFilterPreview(query, 0)).toBeNull();
    },
  );

  it("should return null for a step with a segment, also inside a filter", () => {
    const segment = createMockSegment({
      id: 1,
      table_id: ORDERS_ID,
      name: "Big orders",
    });
    const provider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        segments: [segment],
      }),
    });
    const query = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [TOTAL_ABOVE_100, { type: "segment", id: segment.id }],
        },
      ],
    });
    const queryWithNestedSegment = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            DISCOUNT_IS_POSITIVE,
            {
              type: "operator",
              operator: "or",
              args: [{ type: "segment", id: segment.id }, TOTAL_ABOVE_100],
            },
          ],
        },
      ],
    });

    expect(getFilterPreview(query, 0)).toBeNull();
    expect(getFilterPreview(queryWithNestedSegment, 0)).toBeNull();
  });

  it.each([
    ["without custom columns", false, { features: [] }],
    ["on MongoDB", false, { engine: "mongo" }],
    ["on Oracle", false, { engine: "oracle" }],
    ["on SQL Server", false, { engine: "sqlserver" }],
    ["on PostgreSQL", true, { engine: "postgres" }],
  ])(
    "should preview the filters of a database %s: %s",
    (_, hasPreview, database) => {
      const provider = createMetadataProvider({
        metadata: createMockMetadata({
          databases: [createSampleDatabase(database)],
        }),
      });
      const query = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [TOTAL_ABOVE_100],
          },
        ],
      });

      expect(getFilterPreview(query, 0) !== null).toBe(hasPreview);
    },
  );

  it("should read a custom column's inputs before it, and leave out of both queries the custom columns that no filter or join reads", () => {
    const queryWithoutJoin = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [
            {
              name: "Product key",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "PRODUCT_ID" },
                  { type: "literal", value: 1 },
                ],
              },
            },
            NET,
            {
              name: "Double net",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "Net" },
                  { type: "literal", value: 2 },
                ],
              },
            },
            {
              name: "Unused",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "SUBTOTAL" },
                  { type: "literal", value: 2 },
                ],
              },
            },
          ],
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "Double net" },
                { type: "column", name: "SUBTOTAL" },
              ],
            },
          ],
        },
      ],
    });

    const query = joinProductsOn(queryWithoutJoin, "Product key");

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Total",
      "Tax",
      "Net",
      "Double net",
      "Subtotal",
    ]);
    for (const previewQuery of [preview.query, preview.excludedQuery]) {
      expect(
        Lib.expressions(previewQuery, 0).map(
          (expression) =>
            Lib.displayInfo(previewQuery, 0, expression).displayName,
        ),
      ).toEqual(["Product key", "Net", "Double net", "filter_outcome_1"]);
      expect(Lib.joins(previewQuery, 0)).toHaveLength(1);
      expect(
        getNames(previewQuery, 0, Lib.returnedColumns(previewQuery, 0)),
      ).toEqual([
        "ID",
        "Total",
        "Tax",
        "Subtotal",
        "Product key",
        "Net",
        "Double net",
        "filter_outcome_1",
      ]);
    }
  });

  it("should keep each join with only the joined column that its filter reads, and name each outcome with its join", () => {
    const joinProducts = (alias: string) => ({
      source: { type: "table" as const, id: PRODUCTS_ID },
      strategy: "left-join" as const,
      alias,
    });
    const isWidget = (joinAlias: string): TestFilterSpec => ({
      type: "operator",
      operator: "=",
      args: [
        { type: "column", name: "CATEGORY", joinAlias },
        { type: "literal", value: "Widget" },
      ],
    });
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [joinProducts("First"), joinProducts("Second")],
          filters: [isWidget("First"), isWidget("Second")],
        },
      ],
    });

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "First → Category",
      "Second → Category",
    ]);
    for (const previewQuery of [preview.query, preview.excludedQuery]) {
      expect(
        Lib.joins(previewQuery, 0).map((join) => {
          const fields = Lib.joinFields(join);
          return [
            Lib.displayInfo(previewQuery, 0, join).name,
            Array.isArray(fields) ? getNames(previewQuery, 0, fields) : fields,
          ];
        }),
      ).toEqual([
        ["First", ["First → Category"]],
        ["Second", ["Second → Category"]],
      ]);
    }
    expect(getOutcomeTitles(preview)).toEqual([
      "First → Category is Widget",
      "Second → Category is Widget",
    ]);
  });

  it("should read a column once for each of its buckets, and a repeated bucket once", () => {
    const query = [
      ["year", "=", "2025-01-01"],
      ["month", "=", "2025-05-01"],
      ["year", "!=", "2024-01-01"],
    ].reduce(
      (query, [bucketName, operator, value]) =>
        filterByCreatedAt(
          query,
          bucketName,
          operator === "=" ? "=" : "!=",
          value,
        ),
      createOrdersQuery([]),
    );

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Created At: Year",
      "Created At: Month",
    ]);
  });

  it("should name the outcome of a joined ID filter with its join, apart from the ID of the stage", () => {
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
          filters: [
            {
              type: "operator",
              operator: "=",
              args: [
                { type: "column", name: "ID", joinAlias: "Products" },
                { type: "literal", value: 1 },
              ],
            },
          ],
        },
      ],
    });

    const preview = getPreview(query);

    expect(getNames(preview.query, 0, preview.inputColumns)).toEqual([
      "ID",
      "Products → ID",
    ]);
    expect(getOutcomeTitles(preview)).toEqual(["Products → ID is 1"]);
  });
});

const ID_COLUMN = createMockColumn({
  id: ORDERS.ID,
  name: "ID",
  display_name: "ID",
  base_type: "type/BigInteger",
  semantic_type: "type/PK",
  field_ref: ["field", ORDERS.ID, null],
  source: "fields",
});

const DISCOUNT_COLUMN = createMockColumn({
  id: ORDERS.DISCOUNT,
  name: "DISCOUNT",
  display_name: "Discount",
  base_type: "type/Float",
  field_ref: ["field", ORDERS.DISCOUNT, null],
  source: "fields",
});

const TOTAL_COLUMN = createMockColumn({
  id: ORDERS.TOTAL,
  name: "TOTAL",
  display_name: "Total",
  base_type: "type/Float",
  field_ref: ["field", ORDERS.TOTAL, null],
  source: "fields",
});

function createOutcomeColumn(name: string, baseType: string) {
  return createMockColumn({
    name,
    display_name: name,
    base_type: baseType,
    field_ref: ["expression", name],
    source: "fields",
  });
}

/** One filter on Discount, with SQLite's 1/0 outcomes. */
function setupDiscountPreview() {
  const preview = getPreview(createOrdersQuery([DISCOUNT_IS_POSITIVE]));
  const cols = [
    ID_COLUMN,
    DISCOUNT_COLUMN,
    createOutcomeColumn("filter_outcome_1", "type/Integer"),
  ];
  const toData = (rows: RowValues[]) => createMockDatasetData({ cols, rows });
  return { preview, toData };
}

function createRows(
  count: number,
  createRow: (index: number) => RowValues,
): RowValues[] {
  return Array.from({ length: count }, (_, index) => createRow(index));
}

function getOutcomeTexts(rows: RowValues[], calculatedStart: number) {
  return rows.map((row) => row.slice(calculatedStart));
}

describe("getFilterPreviewData", () => {
  it("should show up to 5 rows of each outcome, and the rows of the other outcome when one has none", () => {
    const { preview, toData } = setupDiscountPreview();
    const matches = toData(createRows(20, (index) => [index, 5, 1]));
    const excluded = toData(createRows(20, (index) => [100 + index, 0, 0]));
    const none = toData([]);

    const getShown = (matches: typeof none, excluded: typeof none) =>
      checkNotNull(getFilterPreviewData(preview, matches, excluded)).rows.map(
        ([id]) => id,
      );

    expect(getShown(matches, excluded)).toEqual([
      0, 1, 2, 3, 4, 100, 101, 102, 103, 104,
    ]);
    expect(getShown(toData([[7, 5, 1]]), excluded)).toEqual([
      7, 100, 101, 102, 103, 104,
    ]);
    expect(getShown(matches, none)).toHaveLength(10);
    expect(getShown(none, excluded)).toHaveLength(10);
    expect(getShown(none, none)).toEqual([]);
  });

  it("should show false and empty outcomes in turn among the excluded rows, the same way for the same results", () => {
    const { preview, toData } = setupDiscountPreview();
    const excluded = toData(
      createRows(20, (index) =>
        index < 15 ? [100 + index, 0, 0] : [100 + index, null, null],
      ),
    );

    const first = checkNotNull(
      getFilterPreviewData(preview, toData([[1, 5, 1]]), excluded),
    );
    const second = checkNotNull(
      getFilterPreviewData(preview, toData([[1, 5, 1]]), excluded),
    );

    // in query order, so the empty outcomes come after the false ones
    expect(first.rows.map(([id, discount]) => [id, discount])).toEqual([
      [1, 5],
      [100, 0],
      [101, 0],
      [102, 0],
      [115, null],
      [116, null],
    ]);
    expect(second.rows).toEqual(first.rows);
  });

  it("should add In result after several filters, named apart from the result columns, and match a filter of an excluded row only for true or 1", () => {
    const preview = getPreview(
      createOrdersQuery([DISCOUNT_IS_POSITIVE, TOTAL_ABOVE_100]),
    );
    const cols: DatasetColumn[] = [
      ID_COLUMN,
      DISCOUNT_COLUMN,
      // a result column can have the name that In result would take
      { ...TOTAL_COLUMN, name: "in_result" },
      createOutcomeColumn("filter_outcome_1", "type/Integer"),
      createOutcomeColumn("filter_outcome_2", "type/Boolean"),
    ];

    const data = checkNotNull(
      getFilterPreviewData(
        preview,
        // the request, not the value, tells that the row matches every filter
        createMockDatasetData({ cols, rows: [[1, 5, 120, "t", null]] }),
        createMockDatasetData({
          cols,
          rows: [
            [2, 5, 50, 1, 0],
            [3, null, 120, null, true],
            [4, 0, 50, "true", "false"],
            [5, 0, 50, 0, false],
          ],
        }),
      ),
    );

    expect(data.cols.map((col) => col.display_name)).toEqual([
      "ID",
      "Discount",
      "Total",
      "Discount is greater than 0",
      "Total is greater than 100",
      "In result",
    ]);
    expect(data.cols.map((col) => col.name).at(-1)).toBe("in_result_2");
    expect(data.filterOutcomes).toEqual({ inResultIndex: 5 });
    expect(getOutcomeTexts(data.rows, data.calculatedStart)).toEqual([
      [true, true, true],
      [true, false, false],
      [false, true, false],
      [false, false, false],
      [false, false, false],
    ]);
  });

  it("should not show results that miss an outcome, show other columns, or have rows without one value per column", () => {
    const { preview, toData } = setupDiscountPreview();
    const outcome = createOutcomeColumn("filter_outcome_1", "type/Integer");
    const matches = toData([[1, 5, 1]]);
    const withoutOutcome = createMockDatasetData({
      cols: [ID_COLUMN, DISCOUNT_COLUMN],
      rows: [[1, 5]],
    });
    const withIdOnly = createMockDatasetData({
      cols: [ID_COLUMN, outcome],
      rows: [[1, 1]],
    });
    const withDiscountOnly = createMockDatasetData({
      cols: [DISCOUNT_COLUMN, outcome],
      rows: [[0, 0]],
    });

    expect(getFilterPreviewData(preview, matches, withoutOutcome)).toBeNull();
    expect(
      getFilterPreviewData(preview, withIdOnly, withDiscountOnly),
    ).toBeNull();
    expect(getFilterPreviewData(preview, matches, toData([[2, 0]]))).toBeNull();
    expect(
      getFilterPreviewData(preview, matches, toData([[2, 0, 0, 9]])),
    ).toBeNull();
  });

  it("should show the remapped values of both results", () => {
    const preview = getPreview(
      createOrdersQuery([
        {
          type: "operator",
          operator: "=",
          args: [
            { type: "column", name: "PRODUCT_ID" },
            { type: "literal", value: 1 },
          ],
        },
      ]),
    );
    const cols: DatasetColumn[] = [
      ID_COLUMN,
      createMockColumn({
        id: ORDERS.PRODUCT_ID,
        name: "PRODUCT_ID",
        display_name: "Product ID",
        field_ref: ["field", ORDERS.PRODUCT_ID, null],
        source: "fields",
        remapped_to: "TITLE",
      }),
      createOutcomeColumn("filter_outcome_1", "type/Boolean"),
      createMockColumn({
        id: PRODUCTS.TITLE,
        name: "TITLE",
        display_name: "Product → Title",
        field_ref: [
          "field",
          PRODUCTS.TITLE,
          { "source-field": ORDERS.PRODUCT_ID },
        ],
        source: "fields",
        remapped_from: "PRODUCT_ID",
      }),
    ];

    const data = checkNotNull(
      getFilterPreviewData(
        preview,
        createMockDatasetData({ cols, rows: [[1, 1, true, "Blue widget"]] }),
        createMockDatasetData({ cols, rows: [[2, 2, false, "Red gizmo"]] }),
      ),
    );

    expect(data.cols.map((col) => col.display_name)).toEqual([
      "ID",
      "Product ID",
      "Product ID is 1",
    ]);
    expect(data.rows).toEqual([
      [1, 1, true],
      [2, 2, false],
    ]);
    expect([...(data.cols[1].remapping ?? [])]).toEqual([
      [1, "Blue widget"],
      [2, "Red gizmo"],
    ]);
  });
});
