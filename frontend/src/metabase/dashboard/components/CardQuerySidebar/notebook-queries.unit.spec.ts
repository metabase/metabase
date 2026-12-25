import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { TableId } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { ORDERS_ID, PEOPLE_ID } from "metabase-types/api/mocks/presets";

import { getCombinedQuestion, getNotebookQueries } from "./notebook-queries";
import { replaceSeriesQuery, restoreCardDraft } from "./restore-session";

interface CardOpts {
  id: number;
  tableId?: TableId;
  operator?: "count" | "sum";
  groupsBy?: string;
}

function createCard({
  id,
  tableId = ORDERS_ID,
  operator = "count",
  groupsBy = "CREATED_AT",
}: CardOpts) {
  const args =
    operator === "sum" ? [{ type: "column" as const, name: "TOTAL" }] : [];
  return createMockCard({
    id,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: tableId },
          aggregations: [{ type: "operator", operator, args }],
          breakouts: [{ type: "column", name: groupsBy }],
        },
      ],
    }),
  });
}

function setup({ cards }: { cards: CardOpts[] }) {
  return restoreCardDraft(
    // negative ids: the dashboard's own cards
    cards.map(createCard),
    [],
    (card) => new Question(card, SAMPLE_METADATA),
  );
}

describe("getNotebookQueries", () => {
  it("puts series with the same data and groupings in one query", () => {
    const draft = setup({
      cards: [{ id: -1 }, { id: -2, operator: "sum" }],
    });
    expect(getNotebookQueries(draft)).toEqual([
      {
        seriesIds: draft.series.map(({ id }) => id),
        label: "Count, Sum of Total",
      },
    ]);
  });

  it("gives series from different tables a query each", () => {
    const draft = setup({
      cards: [
        { id: -1 },
        { id: -2, tableId: PEOPLE_ID },
        { id: -3, operator: "sum" },
      ],
    });
    const [orders, people, total] = draft.series.map(({ id }) => id);
    expect(getNotebookQueries(draft).map(({ seriesIds }) => seriesIds)).toEqual(
      [[orders, total], [people]],
    );
  });

  it("gives series with different groupings a query each", () => {
    const draft = setup({
      cards: [{ id: -1 }, { id: -2, operator: "sum", groupsBy: "USER_ID" }],
    });
    expect(getNotebookQueries(draft)).toHaveLength(2);
  });

  it("doesn't add other series to the query that is being edited", () => {
    const draft = setup({
      cards: [{ id: -1 }, { id: -2, operator: "sum" }],
    });
    expect(getNotebookQueries(draft, [draft.series[0].id])).toHaveLength(2);
  });
});

describe("getCombinedQuestion", () => {
  it("measures what all the series do, and reads back as the same series", () => {
    const draft = setup({
      cards: [{ id: -1 }, { id: -2, operator: "sum" }],
    });
    const seriesIds = draft.series.map(({ id }) => id);
    const question = getCombinedQuestion(draft, seriesIds);
    if (question == null) {
      throw new Error("No combined question");
    }
    expect(Lib.aggregations(question.query(), -1)).toHaveLength(2);
    expect(Lib.breakouts(question.query(), -1)).toHaveLength(1);

    const result = replaceSeriesQuery(draft, seriesIds, question);
    expect(result.draft.breakouts).toHaveLength(1);
    expect(getNotebookQueries(result.draft)).toEqual([
      { seriesIds: result.seriesIds, label: "Count, Sum of Total" },
    ]);
  });
});
