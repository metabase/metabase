import _ from "underscore";

import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { Card, TestQuerySpec } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockMeasure,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type {
  SummaryDimensionItem,
  SummaryDimensionWellId,
  SummaryDragItem,
  SummaryField,
  SummaryFieldSection,
} from "./types";
import {
  addField,
  areQueriesEqual,
  canDropOnWell,
  changeDimensionBucket,
  changeValueOperator,
  clearWell,
  dropOnWell,
  filterFieldSections,
  filterFunctionItems,
  getColumnFunctionItems,
  getDimensionItems,
  getFieldSections,
  getFunctionFieldSections,
  getValueItems,
  getWellFieldSections,
  hasNewSummaryClause,
  replaceWellWithField,
} from "./utils";

const STAGE_INDEX = -1;
const GROUPING_WELL_IDS: SummaryDimensionWellId[] = ["columns", "rows"];

type TestAggregation = NonNullable<
  TestQuerySpec["stages"][number]["aggregations"]
>[number];

const SUM_OF_DOUBLE_TOTAL: TestAggregation = {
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
};

function createOrdersQuery(spec: TestQuerySpec = DEFAULT_TEST_QUERY) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, spec);
}

function createProviderWithMetricAndMeasure() {
  const metric = createMockCard({
    id: 1,
    name: "Revenue",
    type: "metric",
    table_id: ORDERS_ID,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", fieldId: ORDERS.SUBTOTAL }],
            },
          ],
        },
      ],
    }),
  });
  const measure = createMockMeasure({
    id: 1,
    name: "Order count",
    table_id: ORDERS_ID,
    definition: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
        },
      ],
    }),
  });
  return createMetadataProvider({
    metadata: createMockMetadata({
      databases: [createSampleDatabase()],
      questions: [metric],
      measures: [measure],
    }),
  });
}

function createOrdersQueryWithMetricsAndMeasures(
  spec: TestQuerySpec = {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  },
) {
  return Lib.createTestQuery(createProviderWithMetricAndMeasure(), spec);
}

function findField(
  sections: SummaryFieldSection[],
  name: string,
): SummaryField {
  const item = sections
    .flatMap((section) => section.items)
    .find((item) => item.name === name);
  if (item == null) {
    throw new Error(`No field named ${name}`);
  }
  return item.field;
}

// a failed identity assertion on two queries makes jest print their whole structures, which
// never finishes; a boolean keeps the failure readable
function isSameQuery(query: Lib.Query, other: Lib.Query) {
  return Object.is(query, other);
}

function getSectionNames(sections: SummaryFieldSection[]) {
  return sections.map((section) => section.name);
}

function getValueLabels(query: Lib.Query) {
  return getValueItems(query, STAGE_INDEX).map(({ kind, label }) => [
    kind,
    label,
  ]);
}

function getDimensionLabels(query: Lib.Query) {
  return getDimensionItems(query, STAGE_INDEX).map(({ label }) => label);
}

describe("getFieldSections", () => {
  it("lists the source table first, then the tables it links to", () => {
    const sections = getFieldSections(createOrdersQuery(), STAGE_INDEX);

    expect(getSectionNames(sections)).toEqual(["Orders", "Product", "User"]);
  });

  it("lists breakoutable columns with their names and icons", () => {
    const [orders] = getFieldSections(createOrdersQuery(), STAGE_INDEX);

    expect(orders.items.map((item) => item.name)).toEqual([
      "Created At",
      "Discount",
      "ID",
      "Product ID",
      "Quantity",
      "Subtotal",
      "Tax",
      "Total",
      "User ID",
    ]);
    expect(orders.items.find((item) => item.name === "ID")?.icon).toBe("label");
    expect(orders.items.find((item) => item.name === "Total")?.icon).toBe(
      "int",
    );
    expect(orders.items.every((item) => item.field.kind === "column")).toBe(
      true,
    );
  });

  it("lists measures, then metrics, before the tables", () => {
    const sections = getFieldSections(
      createOrdersQueryWithMetricsAndMeasures(),
      STAGE_INDEX,
    );

    expect(
      sections.map((section) => [
        section.name,
        section.items.map((item) => [item.name, item.icon, item.field.kind]),
      ]),
    ).toEqual([
      ["Measures", [["Order count", "ruler", "measure"]]],
      ["Metrics", [["Revenue", "metric", "metric"]]],
      ["Orders", expect.any(Array)],
      ["Product", expect.any(Array)],
      ["User", expect.any(Array)],
    ]);
  });

  it("gives every section and item a distinct key", () => {
    const sections = getFieldSections(
      createOrdersQueryWithMetricsAndMeasures(),
      STAGE_INDEX,
    );
    const sectionKeys = sections.map((section) => section.key);
    const itemKeys = sections.flatMap((section) =>
      section.items.map((item) => `${section.key}/${item.key}`),
    );

    expect(new Set(sectionKeys).size).toBe(sectionKeys.length);
    expect(new Set(itemKeys).size).toBe(itemKeys.length);
  });

  it("lists an explicitly joined table by its join, in place of the link to it", () => {
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [
            {
              source: { type: "table", id: PRODUCTS_ID },
              strategy: "left-join",
            },
          ],
        },
      ],
    });

    expect(getSectionNames(getFieldSections(query, STAGE_INDEX))).toEqual([
      "Orders",
      "Products",
      "User",
    ]);
  });
});

describe("getFieldSections by source", () => {
  const ORDERS_COLUMN_NAMES = [
    "Created At",
    "Discount",
    "ID",
    "Product ID",
    "Quantity",
    "Subtotal",
    "Tax",
    "Total",
    "User ID",
  ];
  const ORDERS_JS_QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  const ORDERS_BY_MONTH_SPEC: TestQuerySpec = {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
    ],
  };

  function createCardSourceQuery(card: Card) {
    const provider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [card],
      }),
    });
    return Lib.createTestQuery(provider, {
      stages: [{ source: { type: "card", id: card.id } }],
    });
  }

  function getSectionItemNames(query: Lib.Query, stageIndex: number) {
    return getFieldSections(query, stageIndex).map((section) => [
      section.name,
      section.items.map((item) => item.name),
    ]);
  }

  it("lists a model's columns under its name, then the tables its keys link to", () => {
    const query = createCardSourceQuery(
      createMockCard({
        id: 1,
        name: "Orders Model",
        type: "model",
        dataset_query: ORDERS_JS_QUERY,
      }),
    );

    expect(getSectionItemNames(query, STAGE_INDEX)).toEqual([
      ["Orders Model", ORDERS_COLUMN_NAMES],
      ["Product", expect.any(Array)],
      ["User", expect.any(Array)],
    ]);
  });

  it("names a model's columns the way the model does", () => {
    const query = createCardSourceQuery(
      createMockCard({
        id: 1,
        name: "Curated Orders",
        type: "model",
        dataset_query: ORDERS_JS_QUERY,
        result_metadata: checkNotNull(createOrdersTable().fields).map((field) =>
          createMockColumn({
            id: Number(field.id),
            name: field.name,
            display_name:
              field.id === ORDERS.TOTAL ? "Revenue" : field.display_name,
            base_type: field.base_type,
            effective_type: field.effective_type,
            semantic_type: field.semantic_type,
            fk_target_field_id: field.fk_target_field_id,
            table_id: ORDERS_ID,
            source: "fields",
            field_ref: ["field", Number(field.id), null],
          }),
        ),
      }),
    );
    const [[sectionName, columnNames]] = getSectionItemNames(
      query,
      STAGE_INDEX,
    );

    expect(sectionName).toBe("Curated Orders");
    expect(columnNames).toContain("Revenue");
    expect(columnNames).not.toContain("Total");
    expect(columnNames).toHaveLength(ORDERS_COLUMN_NAMES.length);
  });

  it("lists only the result columns of a SQL model", () => {
    const query = createCardSourceQuery(
      createMockCard({
        id: 1,
        name: "Native Orders",
        type: "model",
        dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
          query: "select id, total from orders",
        }),
        result_metadata: [
          createMockColumn({
            id: undefined,
            table_id: undefined,
            name: "ID",
            display_name: "ID",
            base_type: "type/BigInteger",
            field_ref: ["field", "ID", { "base-type": "type/BigInteger" }],
          }),
          createMockColumn({
            id: undefined,
            table_id: undefined,
            name: "TOTAL",
            display_name: "Total",
            base_type: "type/Float",
            field_ref: ["field", "TOTAL", { "base-type": "type/Float" }],
          }),
        ],
      }),
    );

    expect(getSectionItemNames(query, STAGE_INDEX)).toEqual([
      ["Native Orders", ["ID", "Total"]],
    ]);
  });

  it("lists only what a saved question returns when the query is built on it", () => {
    const query = createCardSourceQuery(
      createMockCard({
        id: 1,
        name: "Monthly Orders",
        type: "question",
        dataset_query: Lib.createTestJsQuery(
          SAMPLE_PROVIDER,
          ORDERS_BY_MONTH_SPEC,
        ),
      }),
    );

    expect(getSectionItemNames(query, STAGE_INDEX)).toEqual([
      ["Monthly Orders", ["Created At: Month", "Count"]],
    ]);
  });

  it("lists the previous stage's results and the stage's own custom columns on a later stage", () => {
    const query = createOrdersQuery({
      stages: [
        ...ORDERS_BY_MONTH_SPEC.stages,
        {
          expressions: [
            {
              name: "Double",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "count" },
                  { type: "literal", value: 2 },
                ],
              },
            },
          ],
        },
      ],
    });

    expect(getSectionItemNames(query, 1)).toEqual([
      ["Summaries", ["Created At: Month", "Count", "Double"]],
    ]);
  });

  it("keeps listing the table's columns on the first stage of a multi-stage query", () => {
    const query = Lib.appendStage(createOrdersQuery(ORDERS_BY_MONTH_SPEC));

    expect(getSectionItemNames(query, 0)).toEqual([
      ["Orders", ORDERS_COLUMN_NAMES],
      ["Product", expect.any(Array)],
      ["User", expect.any(Array)],
    ]);
  });
});

describe("getWellFieldSections", () => {
  const sections = getFieldSections(
    createOrdersQueryWithMetricsAndMeasures(),
    STAGE_INDEX,
  );

  it("offers Count of rows, measures and metrics, then the columns, to Summarize by", () => {
    const wellSections = getWellFieldSections(sections, "values");

    expect(
      wellSections.map((section) => [
        section.name,
        section.items.map((item) => item.name),
      ]),
    ).toEqual([
      ["Basic", ["Count of rows"]],
      ["Measures", ["Order count"]],
      ["Metrics", ["Revenue"]],
      ["Orders", expect.any(Array)],
      ["Product", expect.any(Array)],
      ["User", expect.any(Array)],
    ]);
  });

  it.each(GROUPING_WELL_IDS)(
    "offers the table columns to the %s well",
    (wellId) => {
      expect(getSectionNames(getWellFieldSections(sections, wellId))).toEqual([
        "Orders",
        "Product",
        "User",
      ]);
    },
  );
});

describe("filterFieldSections", () => {
  const sections = getFieldSections(
    createOrdersQueryWithMetricsAndMeasures(),
    STAGE_INDEX,
  );

  it("returns the sections as they are for an empty search", () => {
    expect(filterFieldSections(sections, "")).toBe(sections);
    expect(filterFieldSections(sections, "   ")).toBe(sections);
  });

  it("keeps only the items whose names contain the search text, ignoring case", () => {
    const matches = filterFieldSections(sections, "  tOTal ");

    expect(
      matches.map((section) => [
        section.name,
        section.items.map((item) => item.name),
      ]),
    ).toEqual([["Orders", ["Subtotal", "Total"]]]);
  });

  it("matches measures and metrics too", () => {
    expect(getSectionNames(filterFieldSections(sections, "e"))).toEqual([
      "Measures",
      "Metrics",
      "Orders",
      "Product",
      "User",
    ]);
  });

  it("returns no sections when nothing matches", () => {
    expect(filterFieldSections(sections, "nothing like this")).toEqual([]);
  });
});

describe("aggregation functions", () => {
  const query = createOrdersQuery();
  const functionItems = getColumnFunctionItems(query, STAGE_INDEX);

  function findFunction(name: string) {
    const item = functionItems.find((item) => item.name === name);
    if (item == null) {
      throw new Error(`No function named ${name}`);
    }
    return item;
  }

  it("offers only the functions that take a column", () => {
    const names = functionItems.map((item) => item.name);

    expect(names).toEqual(
      expect.arrayContaining([
        "Sum of ...",
        "Average of ...",
        "Minimum of ...",
        "Maximum of ...",
      ]),
    );
    expect(names).not.toContain("Count of rows");
  });

  it("finds a function by its name or its short name, ignoring case, and none for a blank text", () => {
    const getNames = (searchText: string) =>
      filterFunctionItems(functionItems, searchText).map((item) => item.name);

    expect(getNames(" AVER ")).toEqual(["Average of ..."]);
    expect(getNames("avg")).toEqual(["Average of ..."]);
    expect(getNames("max")).toEqual(["Maximum of ..."]);
    expect(getNames("  ")).toEqual([]);
  });

  it("keeps the columns that a function takes, and aggregates the picked one with it", () => {
    const sections = getWellFieldSections(
      getFieldSections(query, STAGE_INDEX),
      "values",
    );
    const averageSections = getFunctionFieldSections(
      query,
      STAGE_INDEX,
      sections,
      findFunction("Average of ...").operator,
    );
    const averageItemNames = averageSections.flatMap((section) =>
      section.items.map((item) => item.name),
    );

    expect(getSectionNames(averageSections)).not.toContain("Basic");
    expect(averageItemNames).toEqual(
      expect.arrayContaining(["Total", "Quantity", "Price"]),
    );
    expect(averageItemNames).not.toContain("Category");

    const nextQuery = addField(
      query,
      STAGE_INDEX,
      "values",
      findField(averageSections, "Total"),
    );
    expect(getValueLabels(nextQuery)).toEqual([["column", "Average of Total"]]);
  });
});

describe("getValueItems", () => {
  it("tells a count, a column aggregation, a metric, a measure and a custom expression apart", () => {
    const query = createOrdersQueryWithMetricsAndMeasures({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            { type: "operator", operator: "count" },
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
            { type: "metric", id: 1 },
            { type: "measure", id: 1 },
            {
              type: "operator",
              operator: "*",
              args: [
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
                { type: "literal", value: 2 },
              ],
            },
          ],
        },
      ],
    });

    expect(getValueLabels(query)).toEqual([
      ["count", "Count"],
      ["column", "Sum of Total"],
      ["metric", "Revenue"],
      ["measure", "Order count"],
      ["expression", "Sum of Total × 2"],
    ]);
  });

  it("tells an aggregation of a formula apart from a count", () => {
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            SUM_OF_DOUBLE_TOTAL,
            { type: "operator", operator: "cum-count" },
          ],
        },
      ],
    });

    expect(getValueLabels(query)).toEqual([
      ["expression", "Sum of Total × 2"],
      ["count", "Cumulative count"],
    ]);
  });
});

describe("chip keys", () => {
  it("are distinct for clauses whose labels and names repeat", () => {
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [
            { name: "Total", value: { type: "column", name: "SUBTOTAL" } },
          ],
          aggregations: [
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
            { type: "operator", operator: "count" },
          ],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "year" },
            { type: "column", name: "TOTAL" },
            { type: "column", name: "Total" },
            { type: "column", name: "CREATED_AT", unit: "month" },
          ],
        },
      ],
    });

    const valueKeys = getValueItems(query, STAGE_INDEX).map(({ key }) => key);
    const dimensionKeys = getDimensionItems(query, STAGE_INDEX).map(
      ({ key }) => key,
    );

    expect(valueKeys).toEqual(["sum", "sum_2", "count"]);
    expect(dimensionKeys).toEqual([
      "CREATED_AT",
      "TOTAL",
      "Total_2",
      "CREATED_AT_2",
    ]);
    expect(getDimensionLabels(query)).toEqual([
      "Created At: Year",
      "Total",
      "Total",
      "Created At: Month",
    ]);
  });
});

describe("getDimensionItems", () => {
  it("names breakouts with their bucket", () => {
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "month" },
            {
              type: "column",
              sourceFieldId: ORDERS.PRODUCT_ID,
              name: "CATEGORY",
            },
          ],
        },
      ],
    });

    expect(getDimensionLabels(query)).toEqual([
      "Created At: Month",
      "Product → Category",
    ]);
  });
});

describe("grouping buckets", () => {
  const query = createOrdersQuery({
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [
          { type: "column", name: "CREATED_AT", unit: "month" },
          { type: "column", name: "TOTAL", binning: { strategy: "default" } },
          {
            type: "column",
            sourceFieldId: ORDERS.PRODUCT_ID,
            name: "CATEGORY",
          },
        ],
      },
    ],
  });

  function getBucketNames({ bucketOptions }: SummaryDimensionItem) {
    return bucketOptions.map((option) => option.displayName);
  }

  function getSelectedBucketNames({ bucketOptions }: SummaryDimensionItem) {
    return bucketOptions
      .filter((option) => option.isSelected)
      .map((option) => option.displayName);
  }

  function changeBucket(
    query: Lib.Query,
    itemIndex: number,
    bucketName: string,
  ) {
    const item = getDimensionItems(query, STAGE_INDEX)[itemIndex];
    const option = item.bucketOptions.find(
      (option) => option.displayName === bucketName,
    );
    if (option == null) {
      throw new Error(`No bucket named ${bucketName}`);
    }
    return changeDimensionBucket(query, STAGE_INDEX, item, option);
  }

  it("offers a date grouping its units, the common seven up front, then no bucket", () => {
    const [createdAt] = getDimensionItems(query, STAGE_INDEX);
    const names = getBucketNames(createdAt);

    expect(names.slice(0, createdAt.initialBucketOptionCount)).toEqual([
      "Minute",
      "Hour",
      "Day",
      "Week",
      "Month",
      "Quarter",
      "Year",
    ]);
    expect(names).toContain("Day of week");
    expect(names.at(-1)).toBe("Don't bin");
    expect(getSelectedBucketNames(createdAt)).toEqual(["Month"]);
  });

  it("offers a number grouping its binning strategies, then no binning", () => {
    const [, total] = getDimensionItems(query, STAGE_INDEX);

    expect(getBucketNames(total)).toEqual([
      "Auto bin",
      "10 bins",
      "50 bins",
      "100 bins",
      "Don't bin",
    ]);
    expect(total.initialBucketOptionCount).toBe(5);
    expect(getSelectedBucketNames(total)).toEqual(["Auto bin"]);
  });

  it("offers a coordinate grouping its degree bins, the first five up front", () => {
    const [latitude] = getDimensionItems(
      createOrdersQuery({
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count" }],
            breakouts: [
              {
                type: "column",
                sourceFieldId: ORDERS.USER_ID,
                name: "LATITUDE",
                binning: { strategy: "default" },
              },
            ],
          },
        ],
      }),
      STAGE_INDEX,
    );

    expect(latitude.label).toBe("User → Latitude: Auto binned");
    expect(getBucketNames(latitude)).toEqual([
      "Auto bin",
      "Bin every 0.1 degrees",
      "Bin every 1 degree",
      "Bin every 10 degrees",
      "Bin every 20 degrees",
      "Bin every 0.05 degrees",
      "Bin every 0.01 degrees",
      "Bin every 0.005 degrees",
      "Don't bin",
    ]);
    expect(latitude.initialBucketOptionCount).toBe(5);
    expect(getSelectedBucketNames(latitude)).toEqual(["Auto bin"]);
  });

  it("offers nothing to a grouping that has no units or bins", () => {
    const [, , category] = getDimensionItems(query, STAGE_INDEX);

    expect(category.bucketOptions).toEqual([]);
  });

  it("changes a date grouping's unit in place", () => {
    const yearly = changeBucket(query, 0, "Year");

    expect(getDimensionLabels(yearly)).toEqual([
      "Created At: Year",
      "Total: Auto binned",
      "Product → Category",
    ]);
    const [createdAt] = getDimensionItems(yearly, STAGE_INDEX);
    expect(getSelectedBucketNames(createdAt)).toEqual(["Year"]);
  });

  it("changes a number grouping's bins in place", () => {
    const binned = changeBucket(query, 1, "50 bins");

    expect(getDimensionLabels(binned)).toEqual([
      "Created At: Month",
      "Total: 50 bins",
      "Product → Category",
    ]);
    const [, total] = getDimensionItems(binned, STAGE_INDEX);
    expect(getSelectedBucketNames(total)).toEqual(["50 bins"]);
  });

  it("hands the query back when the change would leave it as it is", () => {
    const groupedTwice = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "year" },
            { type: "column", name: "CREATED_AT", unit: "month" },
          ],
        },
      ],
    });

    expect(
      isSameQuery(changeBucket(groupedTwice, 0, "Year"), groupedTwice),
    ).toBe(true);
    // another grouping of the column already has the unit, so the change is dropped
    expect(
      isSameQuery(changeBucket(groupedTwice, 0, "Month"), groupedTwice),
    ).toBe(true);
    expect(
      getDimensionLabels(changeBucket(groupedTwice, 0, "Quarter")),
    ).toEqual(["Created At: Quarter", "Created At: Month"]);
  });

  it("takes the unit and the bins off", () => {
    const unbinned = changeBucket(
      changeBucket(query, 0, "Don't bin"),
      1,
      "Don't bin",
    );

    expect(getDimensionLabels(unbinned)).toEqual([
      "Created At",
      "Total",
      "Product → Category",
    ]);
    const [createdAt, total] = getDimensionItems(unbinned, STAGE_INDEX);
    expect(getSelectedBucketNames(createdAt)).toEqual(["Don't bin"]);
    expect(getSelectedBucketNames(total)).toEqual(["Don't bin"]);
  });
});

describe("addField", () => {
  const query = createOrdersQueryWithMetricsAndMeasures();
  const sections = getFieldSections(query, STAGE_INDEX);

  function addTimes(query: Lib.Query, fieldName: string, times: number) {
    return _.range(times).reduce(
      (query) =>
        addField(
          query,
          STAGE_INDEX,
          "columns",
          findField(getFieldSections(query, STAGE_INDEX), fieldName),
        ),
      query,
    );
  }

  it.each(GROUPING_WELL_IDS)(
    "groups by a column that is added to the %s well with its default bucket",
    (wellId) => {
      const add = (fieldName: string) =>
        addField(query, STAGE_INDEX, wellId, findField(sections, fieldName));

      expect(getDimensionLabels(add("Created At"))).toEqual([
        "Created At: Month",
      ]);
      expect(getDimensionLabels(add("Total"))).toEqual(["Total: Auto binned"]);
    },
  );

  it("groups by a date again with the next unused unit: coarser, then finer, then the parts of a date", () => {
    const labels = getDimensionLabels(addTimes(query, "Created At", 15));
    expect(labels).toEqual([
      "Created At: Month",
      "Created At: Quarter",
      "Created At: Year",
      "Created At: Week",
      "Created At: Day",
      "Created At: Hour",
      "Created At: Minute",
      "Created At: Minute of hour",
      "Created At: Hour of day",
      "Created At: Day of week",
      "Created At: Day of month",
      "Created At: Day of year",
      "Created At: Week of year",
      "Created At: Month of year",
      "Created At: Quarter of year",
    ]);
  });

  it("starts from the default unit when another one is in use", () => {
    const groupedByYear = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [{ type: "column", name: "CREATED_AT", unit: "year" }],
        },
      ],
    });

    expect(
      getDimensionLabels(addTimes(groupedByYear, "Created At", 3)),
    ).toEqual([
      "Created At: Year",
      "Created At: Month",
      "Created At: Quarter",
      "Created At: Week",
    ]);
  });

  it("groups by a number again with the next unused bins, never unbinned", () => {
    const binned = addTimes(query, "Total", 4);

    expect(getDimensionLabels(binned)).toEqual([
      "Total: Auto binned",
      "Total: 10 bins",
      "Total: 50 bins",
      "Total: 100 bins",
    ]);
    expect(isSameQuery(addTimes(binned, "Total", 1), binned)).toBe(true);
  });

  it("leaves the query alone once every unit is in use, or the column has none", () => {
    const everyUnit = addTimes(query, "Created At", 15);
    const category = addTimes(query, "Category", 1);

    expect(isSameQuery(addTimes(everyUnit, "Created At", 1), everyUnit)).toBe(
      true,
    );
    expect(isSameQuery(addTimes(category, "Category", 1), category)).toBe(true);
  });

  it("sums a number dropped on Summarize by, and counts the distinct values of a text", () => {
    const total = findField(sections, "Total");
    const category = findField(sections, "Category");
    const summed = addField(query, STAGE_INDEX, "values", total);
    const counted = addField(summed, STAGE_INDEX, "values", category);

    expect(getValueLabels(counted)).toEqual([
      ["column", "Sum of Total"],
      ["column", "Distinct values of Category"],
    ]);
  });

  it("adds Count of rows, a metric and a measure once each", () => {
    const count: SummaryField = { kind: "count" };
    const revenue = findField(sections, "Revenue");
    const orderCount = findField(sections, "Order count");
    const withAll = [count, revenue, orderCount].reduce(
      (query, field) => addField(query, STAGE_INDEX, "values", field),
      query,
    );

    expect(getValueLabels(withAll)).toEqual([
      ["count", "Count"],
      ["metric", "Revenue"],
      ["measure", "Order count"],
    ]);
    expect(
      isSameQuery(addField(withAll, STAGE_INDEX, "values", count), withAll),
    ).toBe(true);
    expect(
      isSameQuery(addField(withAll, STAGE_INDEX, "values", revenue), withAll),
    ).toBe(true);
    expect(
      isSameQuery(
        addField(withAll, STAGE_INDEX, "values", orderCount),
        withAll,
      ),
    ).toBe(true);
  });

  it.each<{ name: string; aggregation: TestAggregation; label: string[] }>([
    {
      name: "an aggregation of a formula",
      aggregation: SUM_OF_DOUBLE_TOTAL,
      label: ["expression", "Sum of Total × 2"],
    },
    {
      name: "a cumulative count",
      aggregation: { type: "operator", operator: "cum-count" },
      label: ["count", "Cumulative count"],
    },
  ])("adds Count of rows once next to $name", ({ aggregation, label }) => {
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [aggregation],
        },
      ],
    });
    const count: SummaryField = { kind: "count" };

    const withCount = addField(query, STAGE_INDEX, "values", count);

    expect(getValueLabels(withCount)).toEqual([label, ["count", "Count"]]);
    expect(
      isSameQuery(addField(withCount, STAGE_INDEX, "values", count), withCount),
    ).toBe(true);
  });

  it("leaves a metric out of Group by", () => {
    expect(
      isSameQuery(
        addField(query, STAGE_INDEX, "columns", findField(sections, "Revenue")),
        query,
      ),
    ).toBe(true);
  });
});

describe("areQueriesEqual", () => {
  const query = createOrdersQuery({
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
    ],
  });
  const sections = getFieldSections(query, STAGE_INDEX);

  it("ignores clause ids", () => {
    const rebuilt = replaceWellWithField(
      query,
      STAGE_INDEX,
      "columns",
      findField(sections, "Created At"),
    );

    expect(isSameQuery(query, rebuilt)).toBe(false);
    expect(areQueriesEqual(query, rebuilt)).toBe(true);
  });

  it("tells a different grouping apart", () => {
    const regrouped = replaceWellWithField(
      query,
      STAGE_INDEX,
      "columns",
      findField(sections, "Category"),
    );

    expect(areQueriesEqual(query, regrouped)).toBe(false);
  });
});

describe("replaceWellWithField", () => {
  const query = createOrdersQuery({
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [
          { type: "operator", operator: "count" },
          {
            type: "operator",
            operator: "sum",
            args: [{ type: "column", name: "TOTAL" }],
          },
        ],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
    ],
  });
  const sections = getFieldSections(query, STAGE_INDEX);

  it("swaps the groupings for the column", () => {
    const next = replaceWellWithField(
      query,
      STAGE_INDEX,
      "columns",
      findField(sections, "Category"),
    );

    expect(getDimensionLabels(next)).toEqual(["Product → Category"]);
    expect(getValueLabels(next)).toHaveLength(2);
  });

  it("keeps a column that's already grouped, dropping the other groupings", () => {
    const next = replaceWellWithField(
      query,
      STAGE_INDEX,
      "columns",
      findField(sections, "Created At"),
    );

    expect(getDimensionLabels(next)).toEqual(["Created At: Month"]);
  });

  it("swaps the values for the field", () => {
    const next = replaceWellWithField(query, STAGE_INDEX, "values", {
      kind: "count",
    });

    expect(getValueLabels(next)).toEqual([["count", "Count"]]);
    expect(getDimensionLabels(next)).toEqual(["Created At: Month"]);
  });

  it("clears a well", () => {
    expect(getValueLabels(clearWell(query, STAGE_INDEX, "values"))).toEqual([]);
    expect(
      getDimensionLabels(clearWell(query, STAGE_INDEX, "columns")),
    ).toEqual([]);
  });

  describe("with groupings in Rows", () => {
    const ROW_KEYS = ["CATEGORY"];
    const query = createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count" }],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit: "month" },
            {
              type: "column",
              sourceFieldId: ORDERS.PRODUCT_ID,
              name: "CATEGORY",
            },
          ],
        },
      ],
    });
    const sections = getFieldSections(query, STAGE_INDEX);

    it("swaps only the Columns groupings for the column", () => {
      const next = replaceWellWithField(
        query,
        STAGE_INDEX,
        "columns",
        findField(sections, "Vendor"),
        ROW_KEYS,
      );

      expect(getDimensionLabels(next)).toEqual([
        "Product → Category",
        "Product → Vendor",
      ]);
    });

    it("leaves the query alone when the column is in Rows and can't be grouped again", () => {
      const next = replaceWellWithField(
        query,
        STAGE_INDEX,
        "columns",
        findField(sections, "Category"),
        ROW_KEYS,
      );

      expect(next).toBe(query);
    });

    it("clears the groupings of one well", () => {
      expect(
        getDimensionLabels(clearWell(query, STAGE_INDEX, "columns", ROW_KEYS)),
      ).toEqual(["Product → Category"]);
      expect(
        getDimensionLabels(clearWell(query, STAGE_INDEX, "rows", ROW_KEYS)),
      ).toEqual(["Created At: Month"]);
    });
  });
});

describe("hasNewSummaryClause", () => {
  function createGroupedQuery(unit: "month" | "year") {
    return createOrdersQuery({
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            { type: "operator", operator: "count" },
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
          ],
          breakouts: [
            { type: "column", name: "CREATED_AT", unit },
            { type: "column", sourceFieldId: ORDERS.PRODUCT_ID, name: "ID" },
          ],
        },
      ],
    });
  }

  function replaceGroupings(query: Lib.Query, fieldName: string) {
    const next = replaceWellWithField(
      query,
      STAGE_INDEX,
      "columns",
      findField(getFieldSections(query, STAGE_INDEX), fieldName),
    );
    return {
      labels: getDimensionLabels(next),
      hasNewClause: hasNewSummaryClause(query, next, STAGE_INDEX, "columns"),
    };
  }

  const query = createGroupedQuery("month");

  it("finds a grouping by a column the query didn't group by", () => {
    expect(replaceGroupings(query, "Category")).toEqual({
      labels: ["Product → Category"],
      hasNewClause: true,
    });
  });

  it("finds nothing new when a grouping stays and the others go", () => {
    expect(replaceGroupings(query, "Created At")).toEqual({
      labels: ["Created At: Month"],
      hasNewClause: false,
    });
  });

  it("finds a grouping by the same column with another unit", () => {
    expect(replaceGroupings(createGroupedQuery("year"), "Created At")).toEqual({
      labels: ["Created At: Month"],
      hasNewClause: true,
    });
  });

  it("tells a column from one of the same name in another table", () => {
    expect(getDimensionLabels(query)).toEqual([
      "Created At: Month",
      "Product → ID",
    ]);
    expect(replaceGroupings(query, "ID")).toEqual({
      labels: ["ID"],
      hasNewClause: true,
    });
  });

  it("looks at the values for the values well, and at the groupings for the others", () => {
    const onlyCount = replaceWellWithField(query, STAGE_INDEX, "values", {
      kind: "count",
    });
    const withSubtotal = addField(
      query,
      STAGE_INDEX,
      "values",
      findField(getFieldSections(query, STAGE_INDEX), "Subtotal"),
    );

    expect(getValueLabels(onlyCount)).toEqual([["count", "Count"]]);
    expect(hasNewSummaryClause(query, onlyCount, STAGE_INDEX, "values")).toBe(
      false,
    );
    expect(
      hasNewSummaryClause(query, withSubtotal, STAGE_INDEX, "values"),
    ).toBe(true);
    expect(
      hasNewSummaryClause(query, withSubtotal, STAGE_INDEX, "columns"),
    ).toBe(false);
  });
});

describe("drag and drop", () => {
  const query = createOrdersQueryWithMetricsAndMeasures({
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [
          { type: "operator", operator: "count" },
          {
            type: "operator",
            operator: "sum",
            args: [{ type: "column", name: "TOTAL" }],
          },
          { type: "metric", id: 1 },
        ],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
    ],
  });
  const sections = getFieldSections(query, STAGE_INDEX);
  const fieldDrag = (name: string): SummaryDragItem => ({
    kind: "field",
    field: findField(sections, name),
    label: name,
  });
  const valueDrag = (label: string): SummaryDragItem => {
    const item = getValueItems(query, STAGE_INDEX).find(
      (item) => item.label === label,
    );
    if (item == null) {
      throw new Error(`No value named ${label}`);
    }
    return { kind: "value", item };
  };
  const dimensionDrag = (
    wellId: SummaryDimensionWellId = "columns",
  ): SummaryDragItem => ({
    kind: "dimension",
    item: getDimensionItems(query, STAGE_INDEX)[0],
    wellId,
  });

  it("lets a column field drop on either well, a metric or measure only on Summarize by", () => {
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Quantity"), "values"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Quantity"), "columns"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Order count"), "values"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Order count"), "columns"),
    ).toBe(false);
  });

  it("adds a dropped field the way the list would", () => {
    const grouped = dropOnWell(
      query,
      STAGE_INDEX,
      fieldDrag("Quantity"),
      "columns",
    );
    expect(getDimensionLabels(grouped)).toEqual([
      "Created At: Month",
      "Quantity: Auto binned",
    ]);

    const regrouped = dropOnWell(
      query,
      STAGE_INDEX,
      fieldDrag("Created At"),
      "columns",
    );
    expect(getDimensionLabels(regrouped)).toEqual([
      "Created At: Month",
      "Created At: Quarter",
    ]);

    const summed = dropOnWell(
      query,
      STAGE_INDEX,
      fieldDrag("Quantity"),
      "values",
    );
    expect(getValueLabels(summed).map(([, label]) => label)).toEqual([
      "Count",
      "Sum of Total",
      "Revenue",
      "Sum of Quantity",
    ]);
  });

  it("moves a column value to Group by and a grouping to Summarize by", () => {
    expect(
      canDropOnWell(query, STAGE_INDEX, valueDrag("Sum of Total"), "columns"),
    ).toBe(true);
    const grouped = dropOnWell(
      query,
      STAGE_INDEX,
      valueDrag("Sum of Total"),
      "columns",
    );
    expect(getValueLabels(grouped).map(([, label]) => label)).toEqual([
      "Count",
      "Revenue",
    ]);
    expect(getDimensionLabels(grouped)).toEqual([
      "Created At: Month",
      "Total: Auto binned",
    ]);

    expect(canDropOnWell(query, STAGE_INDEX, dimensionDrag(), "values")).toBe(
      true,
    );
    const summed = dropOnWell(query, STAGE_INDEX, dimensionDrag(), "values");
    expect(getDimensionLabels(summed)).toEqual([]);
    expect(getValueLabels(summed).map(([, label]) => label)).toEqual([
      "Count",
      "Sum of Total",
      "Revenue",
      "Distinct values of Created At",
    ]);
  });

  it("lets Rows take what Group by takes", () => {
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Quantity"), "rows"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, fieldDrag("Order count"), "rows"),
    ).toBe(false);
    expect(
      canDropOnWell(query, STAGE_INDEX, valueDrag("Sum of Total"), "rows"),
    ).toBe(true);
    expect(canDropOnWell(query, STAGE_INDEX, valueDrag("Count"), "rows")).toBe(
      false,
    );

    const grouped = dropOnWell(
      query,
      STAGE_INDEX,
      fieldDrag("Quantity"),
      "rows",
    );
    expect(getDimensionLabels(grouped)).toEqual([
      "Created At: Month",
      "Quantity: Auto binned",
    ]);
  });

  it("lets a grouping chip move to the other grouping well without a change of the query", () => {
    expect(
      canDropOnWell(query, STAGE_INDEX, dimensionDrag("columns"), "rows"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, dimensionDrag("rows"), "columns"),
    ).toBe(true);
    expect(
      canDropOnWell(query, STAGE_INDEX, dimensionDrag("rows"), "rows"),
    ).toBe(false);
    expect(
      dropOnWell(query, STAGE_INDEX, dimensionDrag("columns"), "rows"),
    ).toBe(query);
    expect(
      dropOnWell(query, STAGE_INDEX, dimensionDrag("rows"), "columns"),
    ).toBe(query);
  });

  it("keeps a chip on its own well and keeps non-column values out of Group by", () => {
    expect(
      canDropOnWell(query, STAGE_INDEX, valueDrag("Sum of Total"), "values"),
    ).toBe(false);
    expect(canDropOnWell(query, STAGE_INDEX, dimensionDrag(), "columns")).toBe(
      false,
    );
    expect(
      canDropOnWell(query, STAGE_INDEX, valueDrag("Count"), "columns"),
    ).toBe(false);
    expect(
      canDropOnWell(query, STAGE_INDEX, valueDrag("Revenue"), "columns"),
    ).toBe(false);
    expect(
      isSameQuery(
        dropOnWell(query, STAGE_INDEX, valueDrag("Count"), "columns"),
        query,
      ),
    ).toBe(true);
    expect(
      isSameQuery(
        dropOnWell(query, STAGE_INDEX, dimensionDrag(), "columns"),
        query,
      ),
    ).toBe(true);
  });
});

describe("changeValueOperator", () => {
  const query = createOrdersQuery({
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [
          { type: "operator", operator: "count" },
          {
            type: "operator",
            operator: "sum",
            args: [{ type: "column", name: "TOTAL" }],
          },
        ],
      },
    ],
  });

  it("offers the operators that fit the column, with Sum selected", () => {
    const [, total] = getValueItems(query, STAGE_INDEX);
    if (total.kind !== "column") {
      throw new Error("Expected a column value");
    }
    const options = total.operatorOptions;

    expect(options.map((option) => option.shortName)).toEqual(
      expect.arrayContaining(["sum", "avg", "min", "max", "distinct"]),
    );
    expect(options.map((option) => option.shortName)).not.toContain("count");
    expect(
      options.filter((option) => option.isSelected).map((o) => o.shortName),
    ).toEqual(["sum"]);
  });

  it("replaces the aggregation in place", () => {
    const [, total] = getValueItems(query, STAGE_INDEX);
    if (total.kind !== "column") {
      throw new Error("Expected a column value");
    }
    const average = total.operatorOptions.find(
      (option) => option.shortName === "avg",
    );
    if (average == null) {
      throw new Error("Expected an Average operator");
    }

    const next = changeValueOperator(
      query,
      STAGE_INDEX,
      total,
      average.operator,
    );

    expect(getValueLabels(next)).toEqual([
      ["count", "Count"],
      ["column", "Average of Total"],
    ]);
  });
});
