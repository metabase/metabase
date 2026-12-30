import {
  deserializeCard,
  deserializeCardFromQuery,
  getMetricSeriesWithDefaultDisplay,
  serializeCardForUrl,
} from "metabase/common/utils/card";
import { utf8_to_b64url } from "metabase/utils/encoding";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockDashCardDataSeries,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

describe("deserializeCardFromQuery", () => {
  const MBQL_QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
  const CARD_PAYLOAD = {
    dataset_query: MBQL_QUERY,
    display: "bar",
    visualization_settings: {},
  };
  const WRAPPED_B64 = utf8_to_b64url(JSON.stringify(CARD_PAYLOAD));

  it("should strip /question# prefix and decode the payload", () => {
    expect(deserializeCardFromQuery(`/question#${WRAPPED_B64}`)).toEqual(
      CARD_PAYLOAD,
    );
  });
});

describe("deserializeCard", () => {
  it("should round-trip an MBQL 5 native query with a template tag", () => {
    const datasetQuery = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT * FROM ORDERS WHERE ID = {{id}}",
      templateTags: { id: { type: "number", "display-name": "ID" } },
    });
    const serializedCard = serializeCardForUrl(
      createMockUnsavedCard({ dataset_query: datasetQuery }),
    );

    expect(deserializeCard(serializedCard).dataset_query).toEqual(datasetQuery);
  });

  it("should drop the id, because a card from a link is never a saved one", () => {
    const card = createMockUnsavedCard();
    const serializedCard = utf8_to_b64url(JSON.stringify({ ...card, id: 1 }));

    const deserializedCard = deserializeCard(serializedCard);

    expect(deserializedCard).not.toHaveProperty("id");
    expect(deserializedCard.display).toBe(card.display);
  });
});

describe("getMetricSeriesWithDefaultDisplay", () => {
  function createMetricSeries(query: Lib.Query) {
    return createMockDashCardDataSeries(
      createMockCard({ type: "metric", display: "line" }),
      createMockDataset({ json_query: Lib.toJsQuery(query) }),
    );
  }

  it("uses a number for a metric with an empty filter stage (#84409)", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    });

    const result = getMetricSeriesWithDefaultDisplay(
      [createMetricSeries(Lib.appendStage(query))],
      SAMPLE_PROVIDER,
    );

    expect(result[0].card.display).toBe("scalar");
  });

  it("uses a bar chart for a metric with a binned numeric breakout", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [
            {
              type: "column",
              name: "TOTAL",
              binning: { strategy: "num-bins", numBins: 10 },
            },
          ],
        },
      ],
    });

    const result = getMetricSeriesWithDefaultDisplay(
      [createMetricSeries(query)],
      SAMPLE_PROVIDER,
    );

    expect(result[0].card.display).toBe("bar");
  });

  it("uses a line chart for a metric with a temporal breakout", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [{ type: "column", name: "CREATED_AT" }],
        },
      ],
    });

    const result = getMetricSeriesWithDefaultDisplay(
      [createMetricSeries(query)],
      SAMPLE_PROVIDER,
    );

    expect(result[0].card.display).toBe("line");
  });

  it("preserves the display of regular questions", () => {
    const series = [
      createMockDashCardDataSeries(
        createMockCard({ type: "question", display: "line" }),
        createMockDataset(),
      ),
    ];

    expect(getMetricSeriesWithDefaultDisplay(series, SAMPLE_PROVIDER)).toBe(
      series,
    );
  });
});
