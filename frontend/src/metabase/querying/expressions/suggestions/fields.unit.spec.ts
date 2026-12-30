import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import {
  createMockDatabase,
  createMockField,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  REVIEWS_ID,
} from "metabase-types/api/mocks/presets";

import { columnsForExpressionMode } from "../mode";
import { queryWithAggregation, sharedProvider } from "../test/shared";

import { complete } from "./__support__";
import { suggestFields } from "./fields";

describe("suggestFields", () => {
  function setup() {
    const NAME = createMockField({
      id: 1,
      name: "NAME",
      display_name: "Name",
      base_type: "type/String",
    });

    const EMAIL = createMockField({
      id: 2,
      name: "EMAIL",
      display_name: "Email",
      semantic_type: "type/Email",
      base_type: "type/String",
    });

    const SEATS = createMockField({
      id: 3,
      name: "SEATS",
      display_name: "Seats",
      base_type: "type/Integer",
    });

    const TABLE = createMockTable({
      fields: [NAME, EMAIL, SEATS],
    });

    const DATABASE = createMockDatabase({
      tables: [TABLE],
    });

    const metadata = createMockMetadata({ databases: [DATABASE] });
    const provider = createMetadataProvider({
      databaseId: DATABASE.id,
      metadata,
    });

    const query = Lib.createTestQuery(provider, {
      stages: [{ source: { type: "table", id: TABLE.id } }],
    });

    const stageIndex = 0;
    const expressionIndex = 0;
    const source = suggestFields({
      query,
      stageIndex,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex,
        expressionMode: "expression",
        expressionIndex,
      }),
    });

    return function (doc: string) {
      return complete(source, doc);
    };
  }

  const RESULTS = {
    from: 0,
    to: 3,
    options: [
      {
        label: "[Email]",
        displayLabel: "Email",
        matches: [[0, 2]],
        type: "field",
        icon: "list",
        column: expect.any(Object),
      },
      {
        label: "[Seats]",
        displayLabel: "Seats",
        matches: [[1, 2]],
        type: "field",
        icon: "int",
        column: expect.any(Object),
      },
    ],
  };

  const ALL_RESULTS = {
    from: 0,
    to: 1,
    filter: false,
    options: [
      {
        label: "[Email]",
        displayLabel: "Email",
        type: "field",
        icon: "list",
        column: expect.any(Object),
      },
      {
        label: "[Name]",
        displayLabel: "Name",
        type: "field",
        icon: "list",
        column: expect.any(Object),
      },
      {
        label: "[Seats]",
        displayLabel: "Seats",
        type: "field",
        icon: "int",
        column: expect.any(Object),
      },
    ],
  };

  it("should suggest fields", () => {
    const complete = setup();
    const results = complete("Ema|");
    expect(results).toEqual(RESULTS);
  });

  it("should suggest fields, inside a word", () => {
    const complete = setup();
    const results = complete("Em|a");
    expect(results).toEqual(RESULTS);
  });

  it("should suggest fields when typing [", () => {
    const complete = setup();
    const results = complete("[|");
    expect(results).toEqual(ALL_RESULTS);
  });

  it("should suggest fields when inside []", () => {
    const complete = setup();
    const results = complete("[|]");
    expect(results).toEqual({ ...ALL_RESULTS, to: 2 });
  });

  it("should suggest fields in an open [", () => {
    const complete = setup();
    const results = complete("[Ema|");
    expect(results).toEqual({ ...RESULTS, to: 4 });
  });

  it("should suggest fields in an open [, inside a word", () => {
    const complete = setup();
    const results = complete("[Em|a");
    expect(results).toEqual({ ...RESULTS, to: 4 });
  });

  it("should suggest fields inside []", () => {
    const complete = setup();
    const results = complete("[Ema|]");
    expect(results).toEqual({ ...RESULTS, to: 5 });
  });

  it("should suggest fields in [], inside a word", () => {
    const complete = setup();
    const results = complete("[Em|a]");
    expect(results).toEqual({ ...RESULTS, to: 5 });
  });

  describe("with code assistance", () => {
    async function getLabels(doc: string, tableId = PRODUCTS_ID) {
      const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: tableId } }],
      });
      const source = suggestFields({
        query,
        stageIndex: 0,
        availableColumns: columnsForExpressionMode({
          query,
          stageIndex: 0,
          expressionMode: "expression",
        }),
        hasCodeAssistance: true,
      });
      const result = await complete(source, doc);
      return result?.options.map((option) => option.displayLabel);
    }

    it("should match a typed word against the name of a column, not its join", async () => {
      expect(await getLabels("date|", ORDERS_ID)).toEqual([
        "User → Birth Date",
      ]);
    });

    it("should match the join of a column when the word names it", async () => {
      expect(await getLabels("[Product → Categ|", ORDERS_ID)).toEqual([
        "Product → Category",
      ]);
    });

    it("should suggest only the columns of the type a function argument takes", async () => {
      expect(await getLabels("lower([|")).toEqual([
        "Category",
        "Ean",
        "Title",
        "Vendor",
      ]);
      expect(await getLabels("year([|")).toEqual(["Created At"]);
    });

    it("should suggest every column for an argument of any type", async () => {
      expect(await getLabels("coalesce([|")).toHaveLength(8);
    });

    it("should suggest text and number columns for the column of DistinctIf, and only number columns for the column of SumIf", async () => {
      const distinctIfLabels = await getLabels("DistinctIf([|");
      expect(distinctIfLabels).toHaveLength(8);
      expect(distinctIfLabels).toEqual(
        expect.arrayContaining(["Category", "Price"]),
      );
      expect(await getLabels("DistinctIf([Category], [|")).toHaveLength(8);
      expect(await getLabels("SumIf([|")).toEqual(["ID", "Price", "Rating"]);
    });

    it("should suggest no column for an argument that must be typed out", async () => {
      expect(
        await getLabels("datetimeDiff([Created At], [Created At], [|"),
      ).toEqual([]);
      expect(await getLabels("datetimeAdd([Created At], [|")).toEqual([]);
    });

    it("should suggest only date columns for the column of an interval", async () => {
      expect(await getLabels("interval([|")).toEqual(["Created At"]);
      expect(await getLabels("intervalStartingFrom([|")).toEqual([
        "Created At",
      ]);
    });

    it("should suggest no column for the value of a percentile", async () => {
      expect(await getLabels("Percentile([Price], [|")).toEqual([]);
    });

    it("should use the type of the repeated argument after the defined ones", async () => {
      expect(await getLabels("contains([Title], [Vendor], [|")).toEqual([
        "Category",
        "Ean",
        "Title",
        "Vendor",
      ]);
    });
  });

  it("should suggest foreign fields", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
    const stageIndex = -1;
    const source = suggestFields({
      query,
      stageIndex,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex,
        expressionMode: "expression",
      }),
    });

    const result = complete(source, "[Use|");

    expect(result).toEqual({
      from: 0,
      to: 4,
      options: [
        {
          type: "field",
          label: "[User ID]",
          displayLabel: "User ID",
          icon: "connections",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Address]",
          displayLabel: "User → Address",
          icon: "string",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → City]",
          displayLabel: "User → City",
          icon: "location",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Email]",
          displayLabel: "User → Email",
          icon: "string",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → ID]",
          displayLabel: "User → ID",
          icon: "label",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Latitude]",
          displayLabel: "User → Latitude",
          icon: "location",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Longitude]",
          displayLabel: "User → Longitude",
          icon: "location",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Name]",
          displayLabel: "User → Name",
          icon: "string",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Password]",
          displayLabel: "User → Password",
          icon: "string",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Source]",
          displayLabel: "User → Source",
          icon: "string",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → State]",
          displayLabel: "User → State",
          icon: "location",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Zip]",
          displayLabel: "User → Zip",
          icon: "location",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Birth Date]",
          displayLabel: "User → Birth Date",
          icon: "calendar",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
        {
          type: "field",
          label: "[User → Created At]",
          displayLabel: "User → Created At",
          icon: "calendar",
          column: expect.any(Object),
          matches: [[0, 2]],
        },
      ],
    });
  });

  it("should suggest joined fields", async () => {
    const query = Lib.createTestQuery(sharedProvider, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [
            {
              source: { type: "table", id: REVIEWS_ID },
              strategy: "left-join",
              conditions: [
                {
                  operator: "=",
                  left: {
                    type: "column",
                    name: "PRODUCT_ID",
                  },
                  right: {
                    type: "column",
                    name: "PRODUCT_ID",
                  },
                },
              ],
            },
          ],
        },
      ],
    });
    const stageIndex = -1;
    const source = suggestFields({
      query,
      stageIndex,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex,
        expressionMode: "expression",
      }),
    });

    const result = await complete(source, "Body|");

    expect(result).toEqual({
      from: 0,
      to: 4,
      options: expect.any(Array),
    });

    expect(result?.options[0]).toEqual({
      displayLabel: "Reviews - Product → Body",
      label: "[Reviews - Product → Body]",
      type: "field",
      icon: "string",
      column: expect.any(Object),
      matches: [
        [12, 13],
        [20, 23],
      ],
    });
    expect(result?.options[1]).toEqual({
      displayLabel: "Product ID",
      label: "[Product ID]",
      type: "field",
      icon: "connections",
      column: expect.any(Object),
      matches: [
        [2, 3],
        [9, 9],
      ],
    });
  });

  it("should suggest nested query fields", () => {
    const queryWithAggregation = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            {
              type: "operator",
              operator: "count",
            },
          ],
          breakouts: [
            {
              type: "column",
              name: "TOTAL",
            },
          ],
        },
      ],
    });

    const query = Lib.appendStage(queryWithAggregation);
    const stageIndexAfterNesting = 1;

    const source = suggestFields({
      query,
      stageIndex: stageIndexAfterNesting,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex: stageIndexAfterNesting,
        expressionMode: "expression",
      }),
    });

    const result = complete(source, "T|");
    expect(result).toEqual({
      from: 0,
      to: 1,
      options: [
        {
          type: "field",
          label: "[Total]",
          displayLabel: "Total",
          icon: "int",
          column: expect.any(Object),
          matches: [
            [0, 0],
            [2, 2],
          ],
        },
        {
          type: "field",
          label: "[Count]",
          displayLabel: "Count",
          icon: "int",
          column: expect.any(Object),
          matches: [[4, 4]],
        },
      ],
    });
  });

  it("should suggest aggregated columns of the previous stage in filter mode (metabase#14776)", async () => {
    const summarizedQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
          ],
          breakouts: [{ type: "column", name: "CREATED_AT" }],
        },
      ],
    });
    const query = Lib.appendStage(summarizedQuery);
    const stageIndex = 1;

    const source = suggestFields({
      query,
      stageIndex,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex,
        expressionMode: "filter",
      }),
    });

    const labelsFor = async (doc: string) =>
      (await complete(source, doc))?.options.map(
        (option) => option.displayLabel,
      );

    expect(await labelsFor("[su|")).toContain("Sum of Total");
    expect(await labelsFor("[sum|")).toContain("Sum of Total");
  });

  it.each(["expression", "filter"] as const)(
    "should not suggest aggregations when expressionMode = %s",
    async (expressionMode) => {
      const query = queryWithAggregation;
      const stageIndex = -1;

      const source = suggestFields({
        query,
        stageIndex,
        availableColumns: columnsForExpressionMode({
          query,
          stageIndex,
          expressionMode,
        }),
      });

      const result = await complete(source, "[Bar aggregat|]");
      const aggregations = result?.options.filter(
        (option) => option.displayLabel === "Bar Aggregation",
      );
      expect(aggregations).toHaveLength(0);
    },
  );

  it("should suggest aggregations when expressionMode = aggregation", async () => {
    const query = queryWithAggregation;
    const stageIndex = -1;
    const source = suggestFields({
      query,
      stageIndex,
      availableColumns: columnsForExpressionMode({
        query,
        stageIndex,
        expressionMode: "aggregation",
      }),
    });

    const result = await complete(source, "[Bar aggregat|]");
    const aggregations = result?.options.filter(
      (option) => option.displayLabel === "Bar Aggregation",
    );
    expect(aggregations).toHaveLength(1);
  });

  it.each(["expression", "filter", "aggregation"] as const)(
    "should suggest aggregations when expressionMode = %s in later stages",
    async (expressionMode) => {
      const query = Lib.appendStage(queryWithAggregation);
      const stageIndex = -1;
      const source = suggestFields({
        query,
        stageIndex,
        availableColumns: columnsForExpressionMode({
          query,
          stageIndex,
          expressionMode,
        }),
      });

      const result = await complete(source, "[Bar aggregat|]");
      const aggregations = result?.options.filter(
        (option) => option.displayLabel === "Bar Aggregation",
      );
      expect(aggregations).toHaveLength(1);
    },
  );
});
