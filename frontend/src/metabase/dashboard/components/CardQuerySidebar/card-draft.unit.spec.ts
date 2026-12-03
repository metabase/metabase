/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. */
import { getSummaryBase } from "metabase/query_builder/components/view/SummarySidebar/utils";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { TableId } from "metabase-types/api";
import { ORDERS_ID, PEOPLE_ID } from "metabase-types/api/mocks/presets";

import {
  type BuiltSeries,
  EMPTY_DRAFT,
  addBreakout,
  addSeries,
  getBreakoutLabel,
  getColumnName,
  getGroupingColumns,
  getSeriesLabel,
  getSeriesQuestion,
  getUnmatchedBreakouts,
  getValueChoices,
  hasTimeBreakout,
  setBreakoutColumn,
  setView,
} from "./card-draft";
import { restoreCardDraft } from "./restore-session";

interface SetupOpts {
  id: string;
  tableId: TableId;
  cardId: number;
}

function setupSeries({ id, tableId, cardId }: SetupOpts): BuiltSeries {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: tableId } }],
  });
  const sourceQuestion = Question.create({
    metadata: SAMPLE_METADATA,
    dataset_query: Lib.toJsQuery(query),
  });
  const base = getSummaryBase(sourceQuestion.query());
  const count = getValueChoices(base).find((choice) => choice.key === "count");
  return {
    kind: "built",
    id,
    cardId,
    sourceQuestion,
    base,
    sourceName: id,
    value: count?.value ?? null,
  };
}

function findColumn(series: BuiltSeries, name: string) {
  const column = getGroupingColumns(series.base).find(
    (column) => getColumnName(series.base, column) === name,
  );
  if (column == null) {
    throw new Error(`No column named ${name}`);
  }
  return column;
}

function getBreakoutNames(series: BuiltSeries, question: Question | null) {
  if (question == null) {
    return null;
  }
  const query = question.query();
  return Lib.breakouts(query, -1).map(
    (breakout) => Lib.displayInfo(query, -1, breakout).displayName,
  );
}

function getFilterNames(question: Question | null) {
  if (question == null) {
    return null;
  }
  const query = question.query();
  return Lib.filters(query, -1).map(
    (filter) => Lib.displayInfo(query, -1, filter).displayName,
  );
}

describe("card draft", () => {
  const orders = setupSeries({ id: "orders", tableId: ORDERS_ID, cardId: -1 });
  const people = setupSeries({ id: "people", tableId: PEOPLE_ID, cardId: -2 });

  it("offers a count and the table's columns to measure", () => {
    const labels = getValueChoices(orders.base).map((choice) => choice.label);
    expect(labels).toContain("Count of rows");
    expect(labels).toContain("Total");
    expect(getSeriesLabel(orders)).toBe("Count");
  });

  it("matches a date grouping to another table's column of the same name", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addBreakout(
      twoSeries,
      orders,
      findColumn(orders, "Created At"),
    );
    const [breakout] = draft.breakouts;

    expect(getBreakoutLabel(draft, breakout)).toBe("Time");
    expect(hasTimeBreakout(draft)).toBe(true);
    expect(getUnmatchedBreakouts(people, draft.breakouts)).toEqual([]);
    expect(
      getBreakoutNames(orders, getSeriesQuestion(orders, draft.breakouts)),
    ).toEqual(["Created At: Month"]);
    expect(
      getBreakoutNames(people, getSeriesQuestion(people, draft.breakouts)),
    ).toEqual(["Created At: Month"]);
  });

  it("applies the card's time unit and dates to every series", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = setView(
      addBreakout(twoSeries, orders, findColumn(orders, "Created At")),
      { unit: "week", range: "past-30-days" },
    );

    [orders, people].forEach((series) => {
      const question = getSeriesQuestion(series, draft.breakouts, draft.view);
      expect(getBreakoutNames(series, question)).toEqual(["Created At: Week"]);
      expect(getFilterNames(question)).toEqual([
        "Created At is in the previous 30 days",
      ]);
    });
  });

  it("names a grouping that isn't a date after its column", () => {
    const draft = addBreakout(
      addSeries(EMPTY_DRAFT, orders),
      orders,
      findColumn(orders, "Quantity"),
    );
    expect(getBreakoutLabel(draft, draft.breakouts[0])).toBe("Quantity");
    expect(hasTimeBreakout(draft)).toBe(false);
  });

  it("leaves a series off the chart when a grouping has no column for it", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addBreakout(
      twoSeries,
      orders,
      findColumn(orders, "Quantity"),
    );

    expect(getUnmatchedBreakouts(people, draft.breakouts)).toHaveLength(1);
    expect(getSeriesQuestion(people, draft.breakouts)).toBeNull();
    expect(getSeriesQuestion(orders, draft.breakouts)).not.toBeNull();

    const fixed = setBreakoutColumn(
      draft,
      draft.breakouts[0].id,
      people.id,
      findColumn(people, "Zip"),
    );
    expect(getSeriesQuestion(people, fixed.breakouts)).not.toBeNull();
  });

  it("matches a series added later against the groupings the card has", () => {
    const oneSeries = addBreakout(
      addSeries(EMPTY_DRAFT, orders),
      orders,
      findColumn(orders, "Created At"),
    );
    const draft = addSeries(oneSeries, people);
    expect(getUnmatchedBreakouts(people, draft.breakouts)).toEqual([]);
  });

  it("reads series and groupings back from the questions on a card", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addBreakout(
      twoSeries,
      orders,
      findColumn(orders, "Created At"),
    );
    const cards = [orders, people].map((series, index) => ({
      ...getSeriesQuestion(series, draft.breakouts)?.card(),
      id: index + 1,
      name: series.id,
    }));
    const restored = restoreCardDraft(
      // only the fields a question is built from matter here
      cards as Parameters<typeof restoreCardDraft>[0],
      [],
      (card) =>
        Question.create({
          metadata: SAMPLE_METADATA,
          dataset_query: card.dataset_query,
        }),
    );

    expect(restored.series.map(getSeriesLabel)).toEqual(["Count", "Count"]);
    expect(restored.breakouts).toHaveLength(1);
    expect(getBreakoutLabel(restored, restored.breakouts[0])).toBe("Time");
    expect(restored.view.unit).toBe("month");
    expect(
      restored.series.every(
        (series) =>
          series.kind === "built" &&
          getUnmatchedBreakouts(series, restored.breakouts).length === 0,
      ),
    ).toBe(true);
  });
});
