import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { ORDERS, ORDERS_ID } from "metabase-types/api/mocks/presets";

import { type BuiltSeries, getColumnName, getValueChoices } from "./card-draft";
import { getMetricDefaultGrouping } from "./metric-default-grouping";
import { getSummaryBase } from "./summary/utils";

function setupSeries(): BuiltSeries {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  const sourceQuestion = Question.create({
    metadata: SAMPLE_METADATA,
    dataset_query: Lib.toJsQuery(query),
  });
  const base = getSummaryBase(sourceQuestion.query());
  const [count] = getValueChoices(base);
  return {
    kind: "built",
    id: "orders",
    cardId: -1,
    sourceQuestion,
    base,
    sourceName: "Orders",
    value: count?.value ?? null,
  };
}

interface SetupOpts {
  dimensions: Record<string, unknown>[];
}

/** A metric card as the API sends it: with its dimensions, which the `Card` type doesn't list. */
function setupMetric({ dimensions }: SetupOpts): Card {
  const metric: Card & SetupOpts = {
    ...createMockCard({ type: "metric" }),
    dimensions,
  };
  return metric;
}

const createdAt = (overrides: Record<string, unknown> = {}) => ({
  default: true,
  status: "status/active",
  sources: [{ type: "field", "field-id": ORDERS.CREATED_AT }],
  "default-temporal-unit": "week",
  ...overrides,
});

describe("getMetricDefaultGrouping", () => {
  const series = setupSeries();

  it("finds the column and time unit of the metric's default dimension", () => {
    const metric = setupMetric({
      dimensions: [
        { sources: [{ type: "field", "field-id": ORDERS.QUANTITY }] },
        createdAt(),
      ],
    });

    const grouping = getMetricDefaultGrouping(metric, series);

    expect(grouping?.unit).toBe("week");
    expect(grouping && getColumnName(series.base, grouping.column)).toBe(
      "Created At",
    );
  });

  it.each([
    {
      name: "no default dimension",
      dimensions: [createdAt({ default: false })],
    },
    {
      name: "a default dimension that is orphaned",
      dimensions: [createdAt({ status: "status/orphaned" })],
    },
    { name: "no dimensions", dimensions: [] },
  ])("gives nothing for a metric with $name", ({ dimensions }) => {
    expect(
      getMetricDefaultGrouping(setupMetric({ dimensions }), series),
    ).toBeNull();
  });
});
