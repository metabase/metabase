import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import { createMockCard } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getAiFormulaRequest } from "./ai-formula-request";

type GetRequestOptions = {
  prompt?: string;
  source?: string;
  expressionMode?: Lib.ExpressionMode;
  provider?: Lib.MetadataProvider;
};

function getRequest({
  prompt = "add tax",
  source = "",
  expressionMode = "expression",
  provider = SAMPLE_PROVIDER,
}: GetRequestOptions = {}) {
  const query = Lib.createTestQuery(provider, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  return getAiFormulaRequest({
    query,
    stageIndex: 0,
    expressionMode,
    columns: Lib.expressionableColumns(query, 0),
    prompt,
    source,
  });
}

describe("getAiFormulaRequest", () => {
  it("sends the trimmed prompt and formula with the columns and the table", () => {
    const result = getRequest({ prompt: " add tax ", source: " [Tax] " });

    expect(result).toMatchObject({
      status: "ok",
      request: { prompt: "add tax", source: "[Tax]", table_name: "Orders" },
    });
  });

  it.each<Lib.ExpressionMode>(["expression", "filter", "aggregation"])(
    "sends the %s mode",
    (expressionMode) => {
      const result = getRequest({ expressionMode });

      expect(result.status === "ok" && result.request.mode).toBe(
        expressionMode,
      );
    },
  );

  it("sends the metrics of the table only for a summary", () => {
    const provider = createProviderWithMetric("Revenue");

    const summary = getRequest({ expressionMode: "aggregation", provider });
    const filter = getRequest({ expressionMode: "filter", provider });

    expect(summary.status === "ok" && summary.request.metrics).toEqual([
      { name: "[Revenue]" },
    ]);
    expect(filter.status === "ok" && filter.request.metrics).toBeUndefined();
  });

  it("leaves out an empty formula", () => {
    const result = getRequest({ source: "  " });

    expect(result.status === "ok" && result.request.source).toBeUndefined();
  });

  it.each([
    [
      { prompt: "a".repeat(501) },
      "AI generation isn't available because the description is longer than 500 characters.",
    ],
    [
      { source: "1".repeat(2001) },
      "AI can't change an expression longer than 2000 characters.",
    ],
  ])("rejects a request over the endpoint limits", (options, message) => {
    expect(getRequest(options)).toEqual({ status: "error", message });
  });
});

function createProviderWithMetric(name: string) {
  const metric = createMockCard({
    id: 1,
    name,
    type: "metric",
    table_id: ORDERS_ID,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    }),
  });
  const database = createSampleDatabase({
    tables: [
      createOrdersTable({ metrics: [metric] }),
      createPeopleTable(),
      createProductsTable(),
      createReviewsTable(),
    ],
  });
  return createMetadataProvider({
    databaseId: database.id,
    metadata: createMockMetadata({
      databases: [database],
      questions: [metric],
    }),
  });
}
