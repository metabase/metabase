/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. */
import {
  buildSummaryQuery,
  getItemLabels,
} from "metabase/query_builder/components/view/SummarySidebar/utils";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { ORDERS, ORDERS_ID } from "metabase-types/api/mocks/presets";

import { restoreSummarySession } from "./restore-session";

type StageOpts = Omit<
  Parameters<typeof Lib.createTestQuery>[1]["stages"][number],
  "source"
>;

function setup(stage: StageOpts, laterStages: StageOpts[] = []) {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      { source: { type: "table", id: ORDERS_ID }, ...stage },
      ...laterStages,
    ],
  });
  const question = Question.create({
    metadata: SAMPLE_METADATA,
    dataset_query: Lib.toJsQuery(query),
  });
  const session = restoreSummarySession(question);
  const { base, definition } = session;
  const summaryQuery = buildSummaryQuery(base, definition);
  const labels = getItemLabels(base, definition, summaryQuery);
  const getLabels = (items: { id: string }[]) =>
    items.map((item) => labels.get(item.id));
  return {
    session,
    values: getLabels(definition.values),
    columns: getLabels(definition.columns),
    summaryQuery,
    question,
  };
}

describe("restoreSummarySession", () => {
  it("leaves the wells empty for a question that isn't summarized", () => {
    const { values, columns } = setup({});
    expect(values).toEqual([]);
    expect(columns).toEqual([]);
  });

  it("reads a count grouped by a date and a category back into the wells", () => {
    const { values, columns } = setup({
      aggregations: [{ type: "operator", operator: "count", args: [] }],
      breakouts: [
        { type: "column", name: "CREATED_AT", unit: "month" },
        { type: "column", name: "CATEGORY", sourceFieldId: ORDERS.PRODUCT_ID },
      ],
    });
    expect(values).toEqual(["Count"]);
    expect(columns).toEqual(["Created At: Month", "Category"]);
  });

  it("reads a sum of a column back with its calculation", () => {
    const { values } = setup({
      aggregations: [
        {
          type: "operator",
          operator: "sum",
          args: [{ type: "column", name: "TOTAL" }],
        },
      ],
    });
    expect(values).toEqual(["Sum of Total"]);
  });

  it("rebuilds the question's own query from the wells", () => {
    const { summaryQuery, question } = setup({
      aggregations: [{ type: "operator", operator: "count", args: [] }],
      breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
    });
    expect(summaryQuery).not.toBeNull();
    expect(
      summaryQuery &&
        Lib.areLegacyQueriesEqual(
          Lib.toJsQuery(summaryQuery),
          question.datasetQuery(),
        ),
    ).toBe(true);
  });

  it("reads a summary that's filtered afterwards, and keeps the filter", () => {
    const { values, columns, session } = setup(
      {
        aggregations: [{ type: "operator", operator: "count", args: [] }],
        breakouts: [
          { type: "column", name: "TITLE", sourceFieldId: ORDERS.PRODUCT_ID },
        ],
      },
      [
        {
          filters: [
            {
              type: "operator",
              operator: ">=",
              args: [
                { type: "column", name: "count" },
                { type: "literal", value: 110 },
              ],
            },
          ],
        },
      ],
    );
    expect(values).toEqual(["Count"]);
    expect(columns).toEqual(["Title"]);
    expect(session.outputFilters).toHaveLength(1);
  });
});
