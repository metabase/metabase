import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { TableId } from "metabase-types/api";
import { ORDERS_ID, PEOPLE_ID } from "metabase-types/api/mocks/presets";

import {
  type BuiltSeries,
  EMPTY_DRAFT,
  addBreakout,
  addMetricSeries,
  addQuestionSeries,
  addSeries,
  addSplit,
  getBreakoutLabel,
  getColumnName,
  getColumnsOfType,
  getGroupingChoices,
  getGroupingColumns,
  getSeriesLabel,
  getSeriesQuestion,
  getSplitColumns,
  getSplittableSeries,
  getUnmatchedBreakouts,
  getValueChoices,
  hasTimeBreakout,
  removeSeries,
  setBreakoutColumn,
  setView,
} from "./card-draft";
import { restoreCardDraft } from "./restore-session";
import { getSummaryBase } from "./summary/utils";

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
      { unit: "week", range: "previous-30-days" },
    );

    [orders, people].forEach((series) => {
      const question = getSeriesQuestion(series, draft.breakouts, draft.view);
      expect(getBreakoutNames(series, question)).toEqual(["Created At: Week"]);
      expect(getFilterNames(question)).toEqual([
        "Created At is in the previous 30 days",
      ]);
    });
  });

  it.each([
    { columnName: "Quantity", label: "Number" },
    { columnName: "Product → Category", label: "Category" },
    { columnName: "User → State", label: "State" },
    { columnName: "Product ID", label: "Product ID" },
  ])(
    "names a grouping by $columnName after the kind of its column: $label",
    ({ columnName, label }) => {
      const draft = addBreakout(
        addSeries(EMPTY_DRAFT, orders),
        orders,
        findColumn(orders, columnName),
      );
      expect(getBreakoutLabel(draft, draft.breakouts[0])).toBe(label);
      expect(hasTimeBreakout(draft)).toBe(false);
    },
  );

  it("offers a grouping only the columns of its kind", () => {
    const names = getColumnsOfType(people, "time").map((column) =>
      getColumnName(people.base, column),
    );
    expect(names).toEqual(expect.arrayContaining(["Created At", "Birth Date"]));
    expect(names).not.toContain("State");
  });

  it("matches a column joined from another table by its own name", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addBreakout(twoSeries, people, findColumn(people, "State"));
    const column = draft.breakouts[0].columns[orders.id];

    expect(column == null ? null : getColumnName(orders.base, column)).toBe(
      "User → State",
    );
  });

  it("lists the columns of every series once to start a grouping from", () => {
    const draft = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const labels = getGroupingChoices(draft).map((choice) => choice.label);

    expect(labels.filter((label) => label === "Created At")).toHaveLength(1);
    expect(labels).toEqual(expect.arrayContaining(["Total", "Birth Date"]));
    expect(new Set(labels).size).toBe(labels.length);
  });

  it("merges the groupings of an added question into the card's by kind", () => {
    const card = addBreakout(
      addSeries(EMPTY_DRAFT, orders),
      orders,
      findColumn(orders, "Created At"),
    );
    const draft = addQuestionSeries(
      card,
      [people],
      [findColumn(people, "Birth Date"), findColumn(people, "State")],
    );
    const getNames = (series: BuiltSeries) =>
      draft.breakouts.map((breakout) => {
        const column = breakout.columns[series.id];
        return column == null ? null : getColumnName(series.base, column);
      });

    expect(draft.series).toEqual([orders, people]);
    expect(
      draft.breakouts.map((breakout) => getBreakoutLabel(draft, breakout)),
    ).toEqual(["Time", "State"]);
    // the question's own date column, not the one of the same name as the card's
    expect(getNames(people)).toEqual(["Birth Date", "State"]);
    expect(getNames(orders)).toEqual(["Created At", "User → State"]);
  });

  it("groups the first metric on a card as the metric is by default, and later ones as the card is", () => {
    const createdAt = {
      column: findColumn(orders, "Created At"),
      unit: "week" as const,
    };
    const first = addMetricSeries(EMPTY_DRAFT, orders, createdAt);
    expect(first.breakouts.map((b) => getBreakoutLabel(first, b))).toEqual([
      "Time",
    ]);
    expect(first.view.unit).toBe("week");

    expect(addMetricSeries(EMPTY_DRAFT, orders, null).breakouts).toHaveLength(
      0,
    );

    const ungrouped = addSeries(EMPTY_DRAFT, orders);
    const second = addMetricSeries(ungrouped, people, {
      column: findColumn(people, "Created At"),
      unit: undefined,
    });
    expect(second.series).toHaveLength(2);
    expect(second.breakouts).toHaveLength(0);
  });

  it("drops a grouping when the only series that used it is removed", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addBreakout(
      twoSeries,
      orders,
      findColumn(orders, "Product ID"),
    );
    expect(getUnmatchedBreakouts(people, draft.breakouts)).toHaveLength(1);
    expect(removeSeries(draft, orders.id).breakouts).toEqual([]);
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

  it("breaks out one series only, by a column it isn't grouped by", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const grouped = addBreakout(
      twoSeries,
      orders,
      findColumn(orders, "Created At"),
    );
    const names = getSplitColumns(grouped, orders).map((column) =>
      getColumnName(orders.base, column),
    );
    expect(names).toContain("Product → Category");
    expect(names).not.toContain("Created At");

    const draft = addSplit(
      grouped,
      orders,
      findColumn(orders, "Product → Category"),
    );
    const getNames = (series: BuiltSeries) =>
      getBreakoutNames(
        series,
        getSeriesQuestion(series, draft.breakouts, draft.view, draft.splits),
      );
    expect(getNames(orders)).toEqual(["Created At: Month", "Category"]);
    expect(getNames(people)).toEqual(["Created At: Month"]);
    expect(getSplittableSeries(draft)).toEqual([people]);
    expect(removeSeries(draft, orders.id).splits).toEqual([]);
  });

  it("reads back what a series is broken out by, apart from the groupings", () => {
    const twoSeries = addSeries(addSeries(EMPTY_DRAFT, orders), people);
    const draft = addSplit(
      addBreakout(twoSeries, orders, findColumn(orders, "Created At")),
      orders,
      findColumn(orders, "Product → Category"),
    );
    const cards = [orders, people].map((series, index) => ({
      ...getSeriesQuestion(
        series,
        draft.breakouts,
        draft.view,
        draft.splits,
      )?.card(),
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
      [1, 0],
    );
    const [restoredOrders] = restored.series;

    expect(restored.breakouts).toHaveLength(1);
    expect(restored.splits).toHaveLength(1);
    expect(restored.splits[0].seriesId).toBe(restoredOrders.id);
    expect(
      restoredOrders.kind === "built" &&
        getColumnName(restoredOrders.base, restored.splits[0].column),
    ).toBe("Product → Category");
  });
});
