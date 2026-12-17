// Register mocks before loading the modules under test.
// oxfmt-ignore
import {
  PUBLISHED_QUESTION_ENTITY_ID,
  createMockStore,
  mockFetchTableMetadataAndForeignKeys,
  mockRunRtkEndpoint,
  mockSelectMetadataProviderUnfiltered,
  resetTestState,
  stagesOf,
} from "./setup";

import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import { resolveDatasetQuery as resolveDatasetQueryInBundle } from "embedding-sdk-bundle/lib/create-metabase-query";
import { DATA_APP_DEV_RESOURCES_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";
import { cardApi } from "metabase/api";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import * as Lib from "metabase-lib";
import { isObject } from "metabase-types/guards";

import {
  aggregations,
  avg,
  breakout,
  count,
  distinct,
  filter,
  orderBy,
  sum,
} from "..";

import { TEST_METADATA, TEST_SCHEMA } from "./fixtures";

beforeEach(resetTestState);

describe("resolveDatasetQuery", () => {
  it("loads table metadata and passes the public source DSL through Lib.createTestQuery", async () => {
    const store = createMockStore();
    const createdAtMonth = breakout(
      TEST_SCHEMA.tables.orders.fields.createdAt,
      {
        unit: "month",
      },
    );

    const datasetQuery = await resolveDatasetQueryInBundle(store)({
      source: TEST_SCHEMA.tables.orders,
      fields: [
        TEST_SCHEMA.tables.orders.fields.id,
        TEST_SCHEMA.tables.orders.fields.status,
      ],
      filters: [
        TEST_SCHEMA.tables.orders.segments.completed,
        filter(TEST_SCHEMA.tables.orders.fields.status, "=", "paid"),
      ],
      aggregations: [count(), sum(TEST_SCHEMA.tables.orders.fields.amount)],
      breakouts: [createdAtMonth],
      orderBys: [orderBy(createdAtMonth, "desc")],
      limit: 100,
    });

    expect(mockFetchTableMetadataAndForeignKeys).toHaveBeenCalledWith({
      id: 1,
    });

    expect(store.dispatch).toHaveBeenCalledWith({
      type: "fetchTableMetadataAndForeignKeys",
      payload: 1,
    });

    expect(mockSelectMetadataProviderUnfiltered).toHaveBeenCalledWith({}, 1);

    expect(datasetQuery).toMatchObject({
      "lib/type": "mbql/query",
      database: 1,
      stages: [
        {
          "lib/type": "mbql.stage/mbql",
          "source-table": 1,
          fields: [
            ["field", expect.anything(), 100],
            ["field", expect.anything(), 101],
          ],
          filters: [
            ["segment", expect.anything(), 11],
            ["=", expect.anything(), ["field", expect.anything(), 101], "paid"],
          ],
          aggregation: [
            ["count", expect.anything()],
            ["sum", expect.anything(), ["field", expect.anything(), 102]],
          ],
          breakout: [
            [
              "field",
              expect.objectContaining({ "temporal-unit": "month" }),
              103,
            ],
          ],
          "order-by": [
            [
              "desc",
              expect.anything(),
              [
                "field",
                expect.objectContaining({ "temporal-unit": "month" }),
                103,
              ],
            ],
          ],
          limit: 100,
        },
      ],
    });
  });

  it("passes breakout and orderBy binning through Lib.createTestQuery", async () => {
    const { amount } = TEST_SCHEMA.tables.orders.fields;
    const binnedAmountBreakout = breakout(amount, {
      binning: { strategy: "num-bins", numBins: 10 },
    });

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [count()],
      breakouts: [binnedAmountBreakout],
      orderBys: [orderBy(binnedAmountBreakout, "asc")],
    });

    const binnedAmount = [
      "field",
      expect.objectContaining({
        binning: { strategy: "num-bins", "num-bins": 10 },
      }),
      102,
    ];

    expect(stagesOf(datasetQuery)[0]).toMatchObject({
      breakout: [binnedAmount],
      "order-by": [["asc", expect.anything(), binnedAmount]],
    });
  });

  it("passes default binning on a plain breakout object through Lib.createTestQuery", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [count()],
      breakouts: [
        {
          ...TEST_SCHEMA.tables.orders.fields.amount,
          binning: { strategy: "default" },
        },
      ],
    });

    expect(stagesOf(datasetQuery)[0].breakout).toEqual([
      [
        "field",
        expect.objectContaining({ binning: { strategy: "default" } }),
        102,
      ],
    ]);
  });

  it("passes generated table Measures to Lib.createTestQuery measure aggregations", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [TEST_SCHEMA.tables.orders.measures.revenue],
    });

    expect(stagesOf(datasetQuery)[0].aggregation).toEqual([
      ["measure", expect.anything(), 21],
    ]);
  });

  it("accepts id-only table source references", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: { type: "table", id: 1 },
      fields: [TEST_SCHEMA.tables.orders.fields.id],
    });

    expect(datasetQuery).toMatchObject({
      database: 1,
      stages: [
        {
          "source-table": 1,
          fields: [["field", expect.anything(), 100]],
        },
      ],
    });
  });

  it("loads metric aggregation metadata and passes the public table source DSL through Lib.createTestQuery", async () => {
    const store = createMockStore();

    const datasetQuery = await resolveDatasetQueryInBundle(store)({
      source: TEST_SCHEMA.tables.orders,
      filters: [
        TEST_SCHEMA.tables.orders.segments.completed,
        filter(
          TEST_SCHEMA.metrics.revenue.dimensions.orders.status,
          "=",
          "paid",
        ),
      ],
      aggregations: [
        aggregations.metric(TEST_SCHEMA.metrics.revenue, { name: "revenue" }),
        count(),
        sum(TEST_SCHEMA.metrics.revenue.dimensions.orders.amount),
        aggregations.measure(TEST_SCHEMA.tables.orders.measures.revenue, {
          name: "orders",
        }),
      ],
      breakouts: [
        breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.createdAt, {
          unit: "month",
        }),
      ],
      limit: 100,
    });

    expect(mockFetchTableMetadataAndForeignKeys).toHaveBeenCalledWith({
      id: 1,
    });

    expect(mockRunRtkEndpoint).toHaveBeenNthCalledWith(
      1,
      { id: 31 },
      store.dispatch,
      cardApi.endpoints.getCard,
      { forceRefetch: false },
    );

    expect(mockRunRtkEndpoint).toHaveBeenNthCalledWith(
      2,
      31,
      store.dispatch,
      cardApi.endpoints.getCardQueryMetadata,
      { forceRefetch: false },
    );

    expect(datasetQuery).toMatchObject({
      "lib/type": "mbql/query",
      database: 1,
      stages: [
        {
          "lib/type": "mbql.stage/mbql",
          "source-table": 1,
          filters: [
            ["segment", expect.anything(), 11],
            ["=", expect.anything(), ["field", expect.anything(), 101], "paid"],
          ],
          aggregation: [
            ["metric", expect.objectContaining({ name: "revenue" }), 31],
            ["count", expect.anything()],
            ["sum", expect.anything(), ["field", expect.anything(), 102]],
            ["measure", expect.objectContaining({ name: "orders" }), 21],
          ],
          breakout: [
            [
              "field",
              expect.objectContaining({ "temporal-unit": "month" }),
              103,
            ],
          ],
          limit: 100,
        },
      ],
    });
  });

  it("builds metric queries with FK-joined dimension breakouts", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [TEST_SCHEMA.metrics.revenue],
      breakouts: [
        breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.product),
      ],
    });

    expect(datasetQuery).toMatchObject({
      database: 1,
      stages: [
        {
          "source-table": 1,
          aggregation: [["metric", expect.anything(), 31]],
          breakout: [
            ["field", expect.objectContaining({ "source-field": 104 }), 202],
          ],
        },
      ],
    });
  });

  it("filters the dynamic stage on an FK-joined dimension of the static query", async () => {
    const product = TEST_SCHEMA.metrics.revenue.dimensions.orders.product;

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
      {
        source: TEST_SCHEMA.tables.orders,
        aggregations: [TEST_SCHEMA.metrics.revenue],
        breakouts: [breakout(product)],
      },
      { filters: [filter(product, "=", "Widget")] },
    );

    expect(stagesOf(datasetQuery)[1].filters).toEqual([
      [
        "=",
        expect.anything(),
        ["field", expect.anything(), expect.stringContaining("NAME")],
        "Widget",
      ],
    ]);
  });

  it("passes generated metric dimension orderBys through Lib.createTestQuery", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [TEST_SCHEMA.metrics.revenue],
      breakouts: [
        breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.createdAt, {
          unit: "month",
        }),
      ],
      orderBys: [
        orderBy(
          breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.createdAt, {
            unit: "month",
          }),
          "desc",
        ),
      ],
      limit: 12,
    });

    expect(datasetQuery).toMatchObject({
      stages: [
        {
          "source-table": 1,
          aggregation: [["metric", expect.anything(), 31]],
          breakout: [
            [
              "field",
              expect.objectContaining({ "temporal-unit": "month" }),
              103,
            ],
          ],
          "order-by": [
            [
              "desc",
              expect.anything(),
              [
                "field",
                expect.objectContaining({ "temporal-unit": "month" }),
                103,
              ],
            ],
          ],
          limit: 12,
        },
      ],
    });
  });

  it("loads saved question metadata and passes the question source through Lib.createTestQuery", async () => {
    const store = createMockStore();

    const datasetQuery = await resolveDatasetQueryInBundle(store)({
      source: TEST_SCHEMA.questions.ordersQuestion,
    });

    expect(mockFetchTableMetadataAndForeignKeys).not.toHaveBeenCalled();

    expect(mockRunRtkEndpoint).toHaveBeenNthCalledWith(
      1,
      { id: 41 },
      store.dispatch,
      cardApi.endpoints.getCard,
      { forceRefetch: false },
    );

    expect(mockRunRtkEndpoint).toHaveBeenNthCalledWith(
      2,
      41,
      store.dispatch,
      cardApi.endpoints.getCardQueryMetadata,
      { forceRefetch: false },
    );

    expect(datasetQuery).toMatchObject({
      "lib/type": "mbql/query",
      database: 1,
      stages: [
        {
          "lib/type": "mbql.stage/mbql",
          "source-card": 41,
        },
      ],
    });
  });

  it("applies query clauses on top of a saved question source", async () => {
    const totalAmount = sum(TEST_SCHEMA.questions.ordersQuestion.columns[1]);

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.questions.ordersQuestion,
      filters: [
        filter(TEST_SCHEMA.questions.ordersQuestion.columns[0], "=", "paid"),
      ],
      aggregations: [count(), totalAmount],
      breakouts: [
        breakout(TEST_SCHEMA.questions.ordersQuestion.columns[2], {
          unit: "month",
        }),
      ],
      orderBys: [orderBy(totalAmount, "desc")],
      limit: 10,
    });

    expect(datasetQuery).toMatchObject({
      database: 1,
      stages: [
        {
          "source-card": 41,
          // A card stage resolves its columns by name, not by field id.
          filters: [
            [
              "=",
              expect.anything(),
              ["field", expect.anything(), "STATUS"],
              "paid",
            ],
          ],
          aggregation: [
            ["count", expect.anything()],
            ["sum", expect.anything(), ["field", expect.anything(), "AMOUNT"]],
          ],
          breakout: [
            [
              "field",
              expect.objectContaining({ "temporal-unit": "month" }),
              "CREATED_AT",
            ],
          ],
          "order-by": [
            [
              "desc",
              expect.anything(),
              ["aggregation", expect.anything(), expect.anything()],
            ],
          ],
          limit: 10,
        },
      ],
    });
  });

  it("passes percentile aggregations on top of a saved question source", async () => {
    const amount = TEST_SCHEMA.questions.ordersQuestion.columns[1];

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.questions.ordersQuestion,
      filters: [
        filter(TEST_SCHEMA.questions.ordersQuestion.columns[0], "=", "paid"),
      ],
      aggregations: [
        aggregations.percentile(amount, 0.5, { name: "p50" }),
        aggregations.percentile(amount, 0.95, { name: "p95" }),
      ],
      breakouts: [TEST_SCHEMA.questions.ordersQuestion.columns[0]],
    });

    expect(stagesOf(datasetQuery)[0]).toMatchObject({
      "source-card": 41,
      filters: [
        [
          "=",
          expect.anything(),
          ["field", expect.anything(), "STATUS"],
          "paid",
        ],
      ],
      aggregation: [
        [
          "percentile",
          expect.objectContaining({ name: "p50" }),
          ["field", expect.anything(), "AMOUNT"],
          0.5,
        ],
        [
          "percentile",
          expect.objectContaining({ name: "p95" }),
          ["field", expect.anything(), "AMOUNT"],
          0.95,
        ],
      ],
    });
  });

  // A card stage resolves dimensions by name, so a breakout and an orderBy may
  // name the same column through different references.
  it.each([
    ["question column", "table field"],
    ["table field", "question column"],
  ])(
    "orders a grouped saved question query by a breakout given as a %s and an orderBy given as a %s",
    async (breakoutKind) => {
      const questionColumn = TEST_SCHEMA.questions.ordersQuestion.columns[0];
      const tableField = TEST_SCHEMA.tables.orders.fields.status;
      const usesQuestionColumn = breakoutKind === "question column";

      const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
        {
          source: TEST_SCHEMA.questions.ordersQuestion,
          aggregations: [count()],
          breakouts: [usesQuestionColumn ? questionColumn : tableField],
          orderBys: [
            orderBy(usesQuestionColumn ? tableField : questionColumn, "asc"),
          ],
        },
      );

      expect(stagesOf(datasetQuery)[0]).toMatchObject({
        "source-card": 41,
        breakout: [["field", expect.anything(), "STATUS"]],
        "order-by": [["asc", expect.anything(), expect.anything()]],
      });
    },
  );

  it("resolves saved question filters that reuse a generated table field", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.questions.ordersQuestion,
      filters: [filter(TEST_SCHEMA.tables.orders.fields.status, "=", "paid")],
    });

    // The question's STATUS column comes from the orders table, so the table
    // field's `tableId` still matches it.
    expect(stagesOf(datasetQuery)[0].filters).toEqual([
      ["=", expect.anything(), ["field", expect.anything(), "STATUS"], "paid"],
    ]);
  });

  // Ordering alone does not group a query, so the orderBy does not have to
  // match a breakout — `isGroupedQuery` must ignore `orderBys`.
  it("orders an ungrouped saved question query by any result column", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.questions.ordersQuestion,
      orderBys: [
        orderBy(TEST_SCHEMA.questions.ordersQuestion.columns[1], "desc"),
      ],
      limit: 5,
    });

    expect(stagesOf(datasetQuery)[0]).toMatchObject({
      "source-card": 41,
      "order-by": [
        ["desc", expect.anything(), ["field", expect.anything(), "AMOUNT"]],
      ],
      limit: 5,
    });
  });

  // `/api/card/:id/query_metadata` returns empty databases/tables/fields for a
  // user who may read the card but not create queries. Lib then cannot resolve a
  // database and omits `:database`, which `/api/dataset` rejects outright.
  it("sets the database when the user cannot see database metadata", async () => {
    const metadataWithoutDatabases = createMockMetadata({
      questions: Object.values(TEST_METADATA.questions),
    });

    mockSelectMetadataProviderUnfiltered.mockImplementation(
      (_state, databaseId) =>
        Lib.metadataProvider(databaseId, metadataWithoutDatabases),
    );

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.questions.ordersQuestion,
    });

    expect(datasetQuery).toMatchObject({
      database: 1,
      stages: [{ "source-card": 41 }],
    });
  });

  it("applies filters to id-only saved question sources", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: { type: "card", id: 41 },
      filters: [filter({ type: "column", name: "STATUS" }, "=", "paid")],
    });

    expect(datasetQuery).toMatchObject({
      database: 1,
      stages: [
        {
          "source-card": 41,
          filters: [
            [
              "=",
              expect.anything(),
              ["field", expect.anything(), "STATUS"],
              "paid",
            ],
          ],
        },
      ],
    });
  });

  it("passes aggregation result orderBys through Lib.createTestQuery", async () => {
    const avgAmount = avg(TEST_SCHEMA.tables.orders.fields.amount);

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [avgAmount],
      breakouts: [breakout(TEST_SCHEMA.tables.orders.fields.status)],
      orderBys: [orderBy(avgAmount, "desc")],
      limit: 15,
    });

    expect(datasetQuery).toMatchObject({
      stages: [
        {
          aggregation: [
            ["avg", expect.anything(), ["field", expect.anything(), 102]],
          ],
          breakout: [["field", expect.anything(), 101]],
          "order-by": [
            [
              "desc",
              expect.anything(),
              ["aggregation", expect.anything(), expect.anything()],
            ],
          ],
          limit: 15,
        },
      ],
    });
  });

  it("passes metric aggregation result orderBys through Lib.createTestQuery", async () => {
    const avgAmount = avg(TEST_SCHEMA.metrics.revenue.dimensions.orders.amount);

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [TEST_SCHEMA.metrics.revenue, avgAmount],
      breakouts: [
        breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.status),
      ],
      orderBys: [orderBy(avgAmount, "desc")],
      limit: 15,
    });

    expect(datasetQuery).toMatchObject({
      stages: [
        {
          aggregation: [
            ["metric", expect.anything(), 31],
            ["avg", expect.anything(), ["field", expect.anything(), 102]],
          ],
          breakout: [["field", expect.anything(), 101]],
          "order-by": [
            [
              "desc",
              expect.anything(),
              ["aggregation", expect.anything(), expect.anything()],
            ],
          ],
          limit: 15,
        },
      ],
    });
  });

  it("passes metric aggregation orderBys through Lib.createTestQuery", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      aggregations: [TEST_SCHEMA.metrics.revenue],
      breakouts: [
        breakout(TEST_SCHEMA.metrics.revenue.dimensions.orders.status),
      ],
      orderBys: [orderBy(TEST_SCHEMA.metrics.revenue, "desc")],
      limit: 15,
    });

    expect(datasetQuery).toMatchObject({
      stages: [
        {
          aggregation: [["metric", expect.anything(), 31]],
          breakout: [["field", expect.anything(), 101]],
          "order-by": [
            [
              "desc",
              expect.anything(),
              ["aggregation", expect.anything(), expect.anything()],
            ],
          ],
          limit: 15,
        },
      ],
    });
  });
});

describe("resolveDatasetQuery aggregation column names", () => {
  const orders = TEST_SCHEMA.tables.orders;

  it("refuses aggregations that share a column name", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [count(), distinct(orders.fields.status)],
      }),
    ).rejects.toThrow(
      'Breakouts and aggregations need unique column names: Count, Distinct values of Status share the column name "count". Name them apart with the `name` option of `breakout` or of an aggregation helper, or with `aggregations.measure` or `aggregations.metric` for a measure or metric.',
    );
  });

  it("accepts aggregations named apart", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [
        count(),
        distinct(orders.fields.status, { name: "statuses" }),
      ],
    });

    expect(stagesOf(datasetQuery)[0].aggregation).toEqual([
      ["count", expect.anything()],
      [
        "distinct",
        expect.objectContaining({ name: "statuses" }),
        ["field", expect.anything(), 101],
      ],
    ]);
  });

  it("leaves a measure's own name out of its column name", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [orders.measures.revenue],
    });

    expect(stagesOf(datasetQuery)[0].aggregation).toEqual([
      ["measure", expect.not.objectContaining({ name: "Revenue" }), 21],
    ]);
  });

  it("refuses a measure that shares a column name with another aggregation", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [orders.measures.revenue, count()],
      }),
    ).rejects.toThrow('share the column name "count"');
  });

  it("passes a measure through aggregations.measure unchanged without a name", () => {
    expect(aggregations.measure(orders.measures.revenue)).toBe(
      orders.measures.revenue,
    );
  });

  it("names a measure's column with aggregations.measure", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [
        aggregations.measure(orders.measures.revenue, { name: "revenue" }),
        count(),
      ],
    });

    expect(stagesOf(datasetQuery)[0].aggregation).toEqual([
      ["measure", expect.objectContaining({ name: "revenue" }), 21],
      ["count", expect.anything()],
    ]);
  });

  it("refuses an orderBy on a column two aggregations share with the same message", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [count(), distinct(orders.fields.status)],
        breakouts: [breakout(orders.fields.createdAt, { unit: "month" })],
        orderBys: [{ type: "column", name: "count" }],
      }),
    ).rejects.toThrow('share the column name "count"');
  });

  it("refuses named breakouts that share a column name", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [count()],
        breakouts: [
          {
            type: "breakout",
            name: "period",
            column: { ...orders.fields.createdAt, unit: "month" },
          },
          {
            type: "breakout",
            name: "period",
            column: { ...orders.fields.createdAt, unit: "year" },
          },
        ],
      }),
    ).rejects.toThrow('share the column name "period"');
  });

  it("refuses a named breakout that shares an aggregation's column name", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [count()],
        breakouts: [
          { type: "breakout", name: "count", column: orders.fields.status },
        ],
      }),
    ).rejects.toThrow('share the column name "count"');
  });

  it("refuses a field broken out twice without names", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())({
        source: orders,
        aggregations: [count()],
        breakouts: [
          breakout(orders.fields.createdAt, { unit: "month" }),
          breakout(orders.fields.createdAt, { unit: "year" }),
        ],
      }),
    ).rejects.toThrow('share the column name "CREATED_AT"');
  });

  it("accepts a field broken out twice with names", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [count()],
      breakouts: [
        breakout(orders.fields.createdAt, { unit: "month", name: "month" }),
        breakout(orders.fields.createdAt, { unit: "year", name: "year" }),
      ],
    });

    expect(stagesOf(datasetQuery)[0].breakout).toHaveLength(2);
  });

  it("refuses dynamic aggregations that share a column name", async () => {
    await expect(
      resolveDatasetQueryInBundle(createMockStore())(
        {
          source: orders,
          aggregations: [count()],
          breakouts: [breakout(orders.fields.status)],
        },
        {
          aggregations: [count(), distinct({ type: "column", name: "STATUS" })],
        },
      ),
    ).rejects.toThrow('share the column name "count"');
  });
});

describe("resolveDatasetQuery time-interval filters", () => {
  it("passes a relative date window as an amount and a unit", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: TEST_SCHEMA.tables.orders,
      filters: [
        filter(TEST_SCHEMA.tables.orders.fields.createdAt, "time-interval", [
          -24,
          "month",
        ]),
      ],
    });

    expect(stagesOf(datasetQuery)[0].filters).toEqual([
      [
        "time-interval",
        expect.anything(),
        ["field", expect.anything(), 103],
        -24,
        "month",
      ],
    ]);
  });
});

describe("resolveDatasetQuery named breakouts", () => {
  const orders = TEST_SCHEMA.tables.orders;
  const createdMonth = breakout(orders.fields.createdAt, {
    unit: "month",
    name: "created_month",
  });

  it("orders by a named breakout on a joined field through its foreign key", async () => {
    const productName = breakout(
      TEST_SCHEMA.metrics.revenue.dimensions.orders.product,
      { name: "product_name" },
    );

    expect(orderBy(productName, "desc")).toEqual({
      type: "column",
      name: "product_name",
      sourceFieldId: 104,
      direction: "desc",
    });

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [count()],
      breakouts: [productName],
      orderBys: [orderBy(productName, "desc")],
    });

    expect(stagesOf(datasetQuery)[0]["order-by"]).toEqual([
      [
        "desc",
        expect.anything(),
        [
          "field",
          expect.objectContaining({
            name: "product_name",
            "source-field": 104,
          }),
          202,
        ],
      ],
    ]);
  });

  it("names a breakout's result column with breakout's name option", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())({
      source: orders,
      aggregations: [count()],
      breakouts: [createdMonth],
      orderBys: [orderBy(createdMonth, "desc")],
    });

    expect(stagesOf(datasetQuery)[0]).toMatchObject({
      breakout: [
        [
          "field",
          expect.objectContaining({
            name: "created_month",
            "temporal-unit": "month",
          }),
          103,
        ],
      ],
      "order-by": [
        [
          "desc",
          expect.anything(),
          ["field", expect.objectContaining({ name: "created_month" }), 103],
        ],
      ],
    });
  });

  it("resolves a dynamic column by name, ignoring a field ID from another instance", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
      {
        source: orders,
        aggregations: [count()],
        breakouts: [breakout(orders.fields.status)],
      },
      {
        filters: [
          filter({ ...orders.fields.status, fieldId: 999999 }, "=", "paid"),
        ],
      },
    );

    expect(stagesOf(datasetQuery)[1].filters).toEqual([
      ["=", expect.anything(), ["field", expect.anything(), "STATUS"], "paid"],
    ]);
  });

  it("lets a dynamic stage refer to a named breakout by its name", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
      {
        source: orders,
        aggregations: [count()],
        breakouts: [createdMonth],
      },
      {
        filters: [
          filter({ type: "column", name: "created_month" }, "not-null"),
        ],
      },
    );

    expect(stagesOf(datasetQuery)[1].filters).toEqual([
      [
        "not-null",
        expect.anything(),
        ["field", expect.anything(), "created_month"],
      ],
    ]);
  });
});

describe("resolveDatasetQuery in a data app", () => {
  const ordersCountQuery = {
    entityId: PUBLISHED_QUESTION_ENTITY_ID,
    source: TEST_SCHEMA.tables.orders,
    aggregations: [count()],
  };
  const ordersDefinition = {
    entityId: PUBLISHED_QUESTION_ENTITY_ID,
    columns: {
      STATUS: { type: "column", name: "STATUS", jsType: "string" },
      AMOUNT: { type: "column", name: "AMOUNT", jsType: "number" },
    },
  } as const;
  const paidOrders = {
    filters: [filter(ordersDefinition.columns.STATUS, "=", "paid")],
  };
  const QUESTION_FILE = `path:${DATA_APP_DEV_RESOURCES_PATH}/${PUBLISHED_QUESTION_ENTITY_ID}`;
  const mockRepositoryQuestion = () =>
    fetchMock.get(QUESTION_FILE, {
      body: { dataset_query: { database: "Warehouse" } },
    });

  beforeEach(() => {
    EMBEDDING_SDK_CONFIG.isDataApp = true;
    mockRunRtkEndpoint.mockImplementation(async (request) => {
      if (isObject(request) && "card" in request) {
        return {
          [PUBLISHED_QUESTION_ENTITY_ID]: {
            id: 41,
            type: "card",
            status: "ok",
          },
        };
      }
      if (isObject(request) && "query" in request) {
        return { query: TEST_METADATA.questions[41].dataset_query };
      }
      return isObject(request) && request.id === 41
        ? TEST_METADATA.questions[41]
        : undefined;
    });
  });

  afterEach(() => {
    EMBEDDING_SDK_CONFIG.isDataApp = false;
    EMBEDDING_SDK_CONFIG.isDataAppDev = false;
    fetchMock.removeRoutes().clearHistory();
  });

  it("runs the card an older app's table query names by its entityId, without the query's clauses", async () => {
    const datasetQuery =
      await resolveDatasetQueryInBundle(createMockStore())(ordersCountQuery);

    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({ "source-card": 41 }),
    ]);
    expect(stagesOf(datasetQuery)[0]).not.toHaveProperty("aggregation");
  });

  it("runs the question a definition names by its entity ID", async () => {
    const datasetQuery =
      await resolveDatasetQueryInBundle(createMockStore())(ordersDefinition);

    expect(datasetQuery).toMatchObject({ database: 1 });
    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({ "source-card": 41 }),
    ]);
  });

  it("runs the dynamic clauses as a stage on the question a definition names", async () => {
    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
      ordersDefinition,
      paidOrders,
    );

    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({ "source-card": 41 }),
      expect.objectContaining({
        filters: [
          [
            "=",
            expect.anything(),
            ["field", expect.anything(), "STATUS"],
            "paid",
          ],
        ],
      }),
    ]);
  });

  it("runs the repository question's query in the dev preview", async () => {
    EMBEDDING_SDK_CONFIG.isDataAppDev = true;
    mockRepositoryQuestion();

    const datasetQuery =
      await resolveDatasetQueryInBundle(createMockStore())(ordersDefinition);

    expect(datasetQuery).toMatchObject({ database: 1 });
    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({ "source-table": 1 }),
    ]);
    expect(mockRunRtkEndpoint.mock.calls).toEqual([
      [
        { query: { database: "Warehouse" } },
        expect.anything(),
        expect.objectContaining({ name: "getInstanceQuery" }),
        { forceRefetch: false },
      ],
      [
        TEST_METADATA.questions[41].dataset_query,
        expect.anything(),
        expect.objectContaining({ name: "getAdhocQueryMetadata" }),
        { forceRefetch: false },
      ],
    ]);
  });

  it("runs the dynamic clauses as a stage on the query of the repository in the dev preview", async () => {
    EMBEDDING_SDK_CONFIG.isDataAppDev = true;
    mockRepositoryQuestion();

    const datasetQuery = await resolveDatasetQueryInBundle(createMockStore())(
      ordersDefinition,
      paidOrders,
    );

    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({ "source-table": 1 }),
      expect.objectContaining({
        filters: [
          [
            "=",
            expect.anything(),
            ["field", expect.anything(), "STATUS"],
            "paid",
          ],
        ],
      }),
    ]);
  });

  it("throws the dev server's error when the repository has no file for the entity ID", async () => {
    EMBEDDING_SDK_CONFIG.isDataAppDev = true;
    fetchMock.get(QUESTION_FILE, {
      status: 404,
      body: "No YAML file has the entity_id.",
    });

    await expect(
      resolveDatasetQueryInBundle(createMockStore())(ordersDefinition),
    ).rejects.toThrow("No YAML file has the entity_id.");
  });

  describe.each([
    { mode: "a published app", isDataAppDev: false },
    { mode: "the dev preview", isDataAppDev: true },
  ])("in $mode", ({ isDataAppDev }) => {
    beforeEach(() => {
      EMBEDDING_SDK_CONFIG.isDataAppDev = isDataAppDev;
      mockRepositoryQuestion();
    });

    it("refuses two dynamic aggregations with one column name", async () => {
      await expect(
        resolveDatasetQueryInBundle(createMockStore())(ordersDefinition, {
          aggregations: [count(), distinct(ordersDefinition.columns.STATUS)],
        }),
      ).rejects.toThrow("Breakouts and aggregations need unique column names");
    });

    it("refuses a clause on a definition, which would not apply", async () => {
      const filteredDefinition = { ...ordersDefinition, ...paidOrders };

      await expect(
        resolveDatasetQueryInBundle(createMockStore())(filteredDefinition),
      ).rejects.toThrow(
        "Query definitions only support entityId, columns, enabled, but received filters. Pass filters, aggregations, breakouts, orderBys and limit as the second argument of `useMetabaseQuery` or `useMetabaseQueryObject`.",
      );
    });
  });

  it("runs an older app's table query itself in the dev preview", async () => {
    EMBEDDING_SDK_CONFIG.isDataAppDev = true;

    const datasetQuery =
      await resolveDatasetQueryInBundle(createMockStore())(ordersCountQuery);

    expect(stagesOf(datasetQuery)).toEqual([
      expect.objectContaining({
        "source-table": 1,
        aggregation: [expect.anything()],
      }),
    ]);
  });
});
