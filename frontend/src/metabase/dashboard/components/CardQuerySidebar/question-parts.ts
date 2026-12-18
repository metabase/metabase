import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { generateAdhocCardId } from "./adhoc-card";
import {
  type BuiltSeries,
  type CardDraft,
  type DimensionType,
  type OriginQuestion,
  type TimeRange,
  type TimeUnit,
  addBreakout,
  addQuestionSeries,
  addSeries,
  createDraftId,
  getColumnName,
  getCountValue,
  getDimensionType,
  getGroupingColumns,
  getSeriesLabel,
  guessColumn,
  isBuiltSeries,
} from "./card-draft";
import { readQuestionSeries } from "./restore-session";

/*
 * PROTOTYPE: a saved question taken apart, so that one thing it measures, or one of its columns,
 * can go on a card without the rest of the question.
 */

/** One part of a question: the `index`-th thing it measures, or the `index`-th of its columns. */
export type QuestionPart = { kind: "aggregation" | "column"; index: number };

export type QuestionAggregation = { label: string; series: BuiltSeries };

export type QuestionColumn = {
  label: string;
  type: DimensionType;
  column: Lib.ColumnMetadata;
};

export type QuestionParts = {
  aggregations: QuestionAggregation[];
  /**
   * The columns the question groups by. A question that measures nothing lists the columns of
   * its rows instead.
   */
  columns: QuestionColumn[];
  /** The columns the question groups by, for a card that starts from one of its aggregations */
  groupedColumns: Lib.ColumnMetadata[];
  /** The question's rows, counted: what one of its columns groups when it starts a card */
  countSeries: BuiltSeries;
  unit: TimeUnit | undefined;
  range: TimeRange | undefined;
};

/** The parts of a question. `null` for a question written in SQL: it can't be taken apart. */
export function readQuestionParts(
  question: Question,
  fallbackName: string,
  /** The saved question, for the series to remember where they come from */
  originQuestion?: OriginQuestion,
): QuestionParts | null {
  if (Lib.queryDisplayInfo(question.query()).isNative) {
    return null;
  }
  const read = readQuestionSeries(question, {
    fallbackName,
    getSeriesId: () => createDraftId("series"),
    getCardId: () => generateAdhocCardId(),
    originQuestion,
  });
  const [first] = read.series;
  if (first == null) {
    return null;
  }
  const { base } = first;
  const aggregations = read.series
    .filter((series) => series.value != null)
    .map((series) => ({ label: getSeriesLabel(series), series }));
  const groupedColumns = read.columns.filter((column) => column != null);
  const ownColumns = () =>
    getGroupingColumns(base).filter(
      (column) =>
        !Lib.displayInfo(base.query, base.stageIndex, column)
          .isImplicitlyJoinable,
    );
  const columns = aggregations.length > 0 ? groupedColumns : ownColumns();

  return {
    aggregations,
    columns: columns.map((column) => ({
      label: getColumnName(base, column),
      type: getDimensionType(column),
      column,
    })),
    groupedColumns,
    countSeries: {
      kind: "built",
      id: createDraftId("series"),
      cardId: generateAdhocCardId(),
      sourceQuestion: first.sourceQuestion,
      base,
      sourceName: first.sourceName,
      value: getCountValue(),
    },
    unit: read.unit,
    range: read.range,
  };
}

/**
 * The draft with one part of a question added.
 *
 * An aggregation becomes a series. On a card that has series it takes the card's groupings; on
 * an empty card it brings the question's groupings, time unit and dates.
 *
 * A column becomes a grouping, matched against the card's series. On an empty card it groups the
 * count of the question's rows. `null` when no series of the card has such a column, or the card
 * is grouped by it already.
 */
export function addQuestionPart(
  draft: CardDraft,
  parts: QuestionParts,
  part: QuestionPart,
): CardDraft | null {
  const isEmpty = draft.series.length === 0;
  if (part.kind === "aggregation") {
    const aggregation = parts.aggregations[part.index];
    if (aggregation == null) {
      return null;
    }
    if (!isEmpty) {
      return addSeries(draft, aggregation.series);
    }
    return {
      ...addQuestionSeries(draft, [aggregation.series], parts.groupedColumns),
      view: {
        unit: parts.unit ?? draft.view.unit,
        range: parts.range ?? draft.view.range,
      },
    };
  }

  const questionColumn = parts.columns[part.index];
  if (questionColumn == null) {
    return null;
  }
  const { countSeries } = parts;
  if (isEmpty) {
    return {
      ...addBreakout(
        addSeries(draft, countSeries),
        countSeries,
        questionColumn.column,
      ),
      view: { ...draft.view, unit: parts.unit ?? draft.view.unit },
    };
  }
  const builtSeries = draft.series.filter(isBuiltSeries);
  const columns = Object.fromEntries(
    builtSeries.map((series) => [
      series.id,
      guessColumn(series, countSeries, questionColumn.column),
    ]),
  );
  const isSameColumn = (
    series: BuiltSeries,
    a: Lib.ColumnMetadata | null | undefined,
    b: Lib.ColumnMetadata | null | undefined,
  ) =>
    a != null &&
    b != null &&
    getColumnName(series.base, a) === getColumnName(series.base, b);
  const hasMatch = builtSeries.some((series) => columns[series.id] != null);
  const isGroupedAlready = draft.breakouts.some((breakout) =>
    builtSeries.some((series) =>
      isSameColumn(series, breakout.columns[series.id], columns[series.id]),
    ),
  );
  if (!hasMatch || isGroupedAlready) {
    return null;
  }
  return {
    ...draft,
    breakouts: [...draft.breakouts, { id: createDraftId("breakout"), columns }],
  };
}
