import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Card, CardId } from "metabase-types/api";

import {
  generateAdhocCardId,
  getSourceTableOrCardId,
  isAdhocCard,
  toLegacyTableId,
} from "./adhoc-card";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  DEFAULT_VIEW,
  type OriginQuestion,
  type SeriesDraft,
  type SplitDraft,
  type TimeRange,
  type TimeUnit,
  createDraftId,
  findMetricValue,
  findRangeFilter,
  guessColumn,
  isTimeUnit,
} from "./card-draft";
import { getMetricDefaultGrouping } from "./metric-default-grouping";
import {
  type SummarySession,
  getSummarySession,
} from "./summary/summary-session";
import type { SummaryBase, SummaryDefinition } from "./summary/types";
import {
  addCountValue,
  addExpressionValue,
  addMeasureValue,
  addMetricValue,
  changeValueOperator,
  dropOnWell,
  getAggregationRef,
  getAvailableMeasures,
  getAvailableMetrics,
  getSavedAggregationId,
  getSummaryBase,
} from "./summary/utils";

const STAGE_INDEX = -1;

/** The operator a plain aggregation like Count or Sum of Total uses, with its column if it has one. */
function getSelectedOperator(
  { query, stageIndex }: SummaryBase,
  clause: Lib.AggregationClause,
) {
  const operator = Lib.selectedAggregationOperators(
    Lib.availableAggregationOperators(query, stageIndex),
    clause,
  ).find((operator) => Lib.displayInfo(query, stageIndex, operator).selected);
  if (operator == null) {
    return null;
  }
  const { shortName, requiresColumn } = Lib.displayInfo(
    query,
    stageIndex,
    operator,
  );
  const column = Lib.aggregationOperatorColumns(operator).find(
    (column) => Lib.displayInfo(query, stageIndex, column).selected,
  );
  return { shortName, requiresColumn, column };
}

/**
 * `definition` with the value that `clause`, the aggregation at `index`, stands for: the count,
 * a column, a metric, a measure or a formula.
 */
function withAggregation(
  base: SummaryBase,
  definition: SummaryDefinition,
  query: Lib.Query,
  clause: Lib.AggregationClause,
  index: number,
): SummaryDefinition {
  const { displayName } = Lib.displayInfo(query, STAGE_INDEX, clause);
  const operator = getSelectedOperator(base, clause);
  if (operator != null && !operator.requiresColumn) {
    return addCountValue(definition);
  }
  if (operator?.column != null) {
    const withColumn = dropOnWell(
      base,
      definition,
      { kind: "column", column: operator.column, label: displayName },
      "values",
    );
    const value = withColumn.values[withColumn.values.length - 1];
    return value == null || withColumn === definition
      ? definition
      : changeValueOperator(withColumn, value.id, operator.shortName);
  }
  // by id: two metrics or measures can have the same name
  const ref = getAggregationRef(query, STAGE_INDEX, index);
  const metric =
    ref?.type === "metric"
      ? getAvailableMetrics(base, "").find(
          (metric) => getSavedAggregationId(base, metric) === ref.id,
        )
      : undefined;
  if (metric != null) {
    return addMetricValue(base, definition, metric);
  }
  const measure =
    ref?.type === "measure"
      ? getAvailableMeasures(base).find(
          (measure) => getSavedAggregationId(base, measure) === ref.id,
        )
      : undefined;
  if (measure != null) {
    return addMeasureValue(base, definition, measure);
  }
  return addExpressionValue(definition, {
    name: displayName,
    clause: Lib.expressionClause(
      Lib.expressionParts(query, STAGE_INDEX, clause),
    ),
  });
}

function isSummarized(query: Lib.Query, stageIndex: number) {
  return (
    Lib.aggregations(query, stageIndex).length > 0 ||
    Lib.breakouts(query, stageIndex).length > 0
  );
}

/** Whether the step does nothing but filter the step before it, e.g. Count > 10 after a summary. */
function isFilterOnlyStage(query: Lib.Query, stageIndex: number) {
  return (
    !isSummarized(query, stageIndex) &&
    Lib.expressions(query, stageIndex).length === 0 &&
    Lib.joins(query, stageIndex).length === 0 &&
    Lib.orderBys(query, stageIndex).length === 0 &&
    Lib.currentLimit(query, stageIndex) == null
  );
}

/**
 * A query that ends with a summary and then one step of filters on its result, split into the
 * query up to the summary and those filters. `null` for any other shape.
 */
function splitOutputFilters(query: Lib.Query) {
  const stageCount = Lib.stageCount(query);
  const filterStageIndex = stageCount - 1;
  const summaryStageIndex = stageCount - 2;
  if (
    summaryStageIndex < 0 ||
    !isSummarized(query, summaryStageIndex) ||
    !isFilterOnlyStage(query, filterStageIndex)
  ) {
    return null;
  }
  return {
    summarizedQuery: Lib.dropStage(query),
    outputFilters: Lib.filters(query, filterStageIndex).map((clause) => ({
      clause,
      column: Lib.filterParts(query, filterStageIndex, clause)?.column ?? null,
    })),
  };
}

/**
 * PROTOTYPE: the wells of a card whose summary isn't remembered, e.g. an existing question or
 * after a reload, read back from its query: what it groups by goes to "Group by", what it
 * calculates to "Summarize by". Filters on the summary's result are kept. A pivot comes back as
 * plain groupings, and the summary's own sorting is dropped. A card that isn't summarized starts
 * with empty wells.
 */
export function restoreSummarySession(question: Question): SummarySession {
  const split = splitOutputFilters(question.query());
  const query = split?.summarizedQuery ?? question.query();
  const outputFilters = split?.outputFilters ?? [];
  const aggregations = Lib.aggregations(query, STAGE_INDEX);
  const breakouts = Lib.breakouts(query, STAGE_INDEX);
  if (aggregations.length === 0 && breakouts.length === 0) {
    return getSummarySession(question, null);
  }

  const dataQuery = [...aggregations, ...breakouts].reduce(
    (result, clause) => Lib.removeClause(result, STAGE_INDEX, clause),
    query,
  );
  const sourceQuestion = question.setQuery(dataQuery);
  const base = getSummaryBase(dataQuery);

  const withBreakouts = breakouts.reduce(
    (definition: SummaryDefinition, clause) => {
      const column = Lib.breakoutColumn(query, STAGE_INDEX, clause);
      return column == null
        ? definition
        : dropOnWell(
            base,
            definition,
            { kind: "column", column, label: "" },
            "columns",
          );
    },
    { rows: [], columns: [], values: [] },
  );
  const definition = aggregations.reduce(
    (definition, clause, index) =>
      withAggregation(base, definition, query, clause, index),
    withBreakouts,
  );

  return { sourceQuestion, base, definition, outputFilters };
}

const isLinked = (card: Card, linkedCardIds: readonly CardId[]) =>
  linkedCardIds.includes(card.id);

/**
 * Reads a card's series and groupings back from the questions on it. Each thing a question
 * measures becomes a series, and the questions' groupings are lined up by position: the first
 * grouping of every question is the card's first grouping, and so on. The dates shown are read
 * back from the range filter of the first question that has one.
 */
type QuestionSeries = {
  series: BuiltSeries[];
  /** The columns the question groups by, in order: the card's groupings by position */
  columns: (Lib.ColumnMetadata | null)[];
  unit: TimeUnit | undefined;
  range: TimeRange | undefined;
};

/**
 * The series that one question measures, with what it groups by and the time view it implies.
 * A question that measures several things is split into one series each. The range filter is
 * the card's, not the series': it is taken out of the query and given back as `range`, so that
 * another range replaces it and doesn't add a filter.
 */
export function readQuestionSeries(
  question: Question,
  {
    fallbackName,
    metricId,
    getSeriesId,
    getCardId,
    restoredFromCardId,
    originQuestion,
  }: {
    fallbackName: string;
    /** For a saved metric: it becomes a series that uses the metric */
    metricId?: CardId;
    getSeriesId: (valueIndex: number) => string;
    getCardId: (valueIndex: number) => CardId;
    /** The dashboard card's question that the first series stands for, when it gets a new id */
    restoredFromCardId?: CardId;
    /** The saved question that the series are copied from */
    originQuestion?: OriginQuestion;
  },
): QuestionSeries {
  const rangeFilter = findRangeFilter(question.query(), STAGE_INDEX);
  const withoutRange =
    rangeFilter == null
      ? question
      : question.setQuery(
          Lib.removeClause(question.query(), STAGE_INDEX, rangeFilter.clause),
        );
  const { base, definition, sourceQuestion } =
    restoreSummarySession(withoutRange);
  const sourceId = getSourceTableOrCardId(base.query);
  const sourceTable =
    sourceId == null
      ? null
      : Lib.tableOrCardMetadata(base.query, toLegacyTableId(sourceId));
  const sourceName =
    sourceTable == null
      ? fallbackName
      : Lib.displayInfo(base.query, base.stageIndex, sourceTable).displayName;
  const metricValue = metricId != null ? findMetricValue(base, metricId) : null;
  const values =
    metricValue != null
      ? [metricValue]
      : definition.values.length > 0
        ? definition.values
        : [null];
  const columns = [...definition.rows, ...definition.columns].map((dimension) =>
    "column" in dimension ? dimension.column : null,
  );
  // the time unit is the one of the first date grouping
  const unit = columns
    .map((column) => {
      const bucket = column == null ? null : Lib.temporalBucket(column);
      return bucket == null
        ? null
        : Lib.displayInfo(base.query, base.stageIndex, bucket).shortName;
    })
    .find(isTimeUnit);

  const series = values.map(
    (value, valueIndex): BuiltSeries => ({
      kind: "built",
      id: getSeriesId(valueIndex),
      cardId: getCardId(valueIndex),
      sourceQuestion,
      base,
      sourceName,
      value,
      ...(valueIndex === 0 && restoredFromCardId != null
        ? { restoredFromCardId }
        : {}),
      ...(originQuestion != null ? { originQuestion } : {}),
    }),
  );
  return { series, columns, unit, range: rangeFilter?.range };
}

/**
 * Whether the card is the dashboard's own: built on it and not saved yet, or saved as a
 * dashboard question. Only those are changed in place. Any other question becomes a copy that
 * the dashboard owns, so that editing the card never changes a question shared elsewhere.
 */
const isOwnedByDashboard = (card: Card) =>
  isAdhocCard(card) || card.dashboard_id != null;

/** The columns a question groups by, apart: the card's groupings, then the last `splitCount`. */
function splitReadColumns(
  columns: (Lib.ColumnMetadata | null)[],
  splitCount: number,
) {
  const groupingCount = Math.max(columns.length - splitCount, 0);
  return {
    groupingColumns: columns.slice(0, groupingCount),
    splitColumns: columns.slice(groupingCount),
  };
}

const toSplits = (
  series: BuiltSeries,
  columns: (Lib.ColumnMetadata | null)[],
): SplitDraft[] =>
  columns.flatMap((column, index) =>
    column == null
      ? []
      : [{ id: `split-${series.id}-${index}`, seriesId: series.id, column }],
  );

export function restoreCardDraft(
  cards: Card[],
  linkedCardIds: readonly CardId[],
  buildQuestion: (card: Card) => Question,
  /**
   * Per card, by position: how many of the last columns its question groups by are what the
   * series is broken out by, and not groupings of the card.
   */
  splitCounts: readonly number[] = [],
  /** Per card, by position: the saved question it was copied from */
  originQuestions: readonly (OriginQuestion | null)[] = [],
): CardDraft {
  const series: SeriesDraft[] = [];
  const breakouts: BreakoutDraft[] = [];
  const splits: SplitDraft[] = [];
  let unit: TimeUnit | undefined;
  let range: TimeRange | undefined;

  cards.forEach((card, cardIndex) => {
    if (isLinked(card, linkedCardIds)) {
      series.push({
        kind: "linked",
        id: `card-${card.id}`,
        cardId: card.id,
        card,
      });
      return;
    }
    // A saved metric becomes a new series that uses it, as when it is picked in "Add series"
    const isMetric = card.type === "metric";
    const keepsId = !isMetric && isOwnedByDashboard(card);
    const read = readQuestionSeries(buildQuestion(card), {
      fallbackName: card.name,
      metricId: isMetric ? card.id : undefined,
      getSeriesId: (valueIndex) => `card-${card.id}-${valueIndex}`,
      // a question that measures several things is split: the first keeps the question
      getCardId: (valueIndex) =>
        valueIndex === 0 && keepsId ? card.id : generateAdhocCardId(),
      restoredFromCardId: keepsId ? undefined : card.id,
      originQuestion:
        // the panel wrote the counts: it made the questions, whatever `dashboard_id` says
        isMetric || isAdhocCard(card) || splitCounts.length > 0
          ? (originQuestions[cardIndex] ?? undefined)
          : { id: card.id, name: card.name },
    });
    // a saved metric runs grouped by its default dimension, whatever its own query groups by
    const [metricSeries] = read.series;
    const defaultGrouping =
      isMetric && metricSeries != null
        ? getMetricDefaultGrouping(card, metricSeries)
        : null;
    const { groupingColumns, splitColumns } = splitReadColumns(
      read.columns,
      splitCounts[cardIndex] ?? 0,
    );
    const columns =
      defaultGrouping != null ? [defaultGrouping.column] : groupingColumns;
    // the card's time unit and dates are the ones of the first question that has them
    unit ??= defaultGrouping?.unit ?? read.unit;
    range ??= read.range;
    read.series.forEach((readSeries) => {
      series.push(readSeries);
      if (defaultGrouping == null) {
        splits.push(...toSplits(readSeries, splitColumns));
      }
      columns.forEach((column, columnIndex) => {
        const breakout = breakouts[columnIndex] ?? {
          id: `breakout-${columnIndex}`,
          columns: {},
        };
        breakouts[columnIndex] = {
          ...breakout,
          columns: { ...breakout.columns, [readSeries.id]: column },
        };
      });
    });
  });

  return {
    series,
    breakouts,
    splits,
    view: {
      unit: unit ?? DEFAULT_VIEW.unit,
      range: range ?? DEFAULT_VIEW.range,
    },
  };
}

/**
 * The draft with the query of one series replaced, after it was edited in the notebook. The
 * query is read back as in [[restoreCardDraft]]: what it measures becomes the series (several
 * series when it measures several things), and what it groups by goes to the card's groupings by
 * position. Joins, custom columns and filters stay in the series' query. A linked question
 * becomes a series of its own, owned by the dashboard.
 */
export function replaceSeriesQuery(
  draft: CardDraft,
  /** The series the query made before; the first is the one being edited */
  seriesIds: readonly string[],
  question: Question,
): { draft: CardDraft; seriesIds: string[] } {
  const [seriesId] = seriesIds;
  const foundIndex = draft.series.findIndex((series) => series.id === seriesId);
  // a new query is added after the other series
  const index = foundIndex < 0 ? draft.series.length : foundIndex;
  const previous: SeriesDraft | undefined = draft.series[foundIndex];
  const isReplaced = (series: SeriesDraft) => seriesIds.includes(series.id);
  // a built series is the dashboard's own (see restoreCardDraft): it keeps its card
  const keepsId = previous?.kind === "built";
  const read = readQuestionSeries(question, {
    fallbackName:
      previous == null
        ? (question.displayName() ?? "")
        : previous.kind === "linked"
          ? previous.card.name
          : previous.sourceName,
    getSeriesId: (valueIndex) =>
      valueIndex === 0 && previous != null
        ? previous.id
        : createDraftId("series"),
    getCardId: (valueIndex) =>
      valueIndex === 0 && keepsId && previous != null
        ? previous.cardId
        : generateAdhocCardId(),
    restoredFromCardId:
      previous?.kind === "linked"
        ? previous.cardId
        : previous?.kind === "built"
          ? previous.restoredFromCardId
          : undefined,
  });
  const series = [
    ...draft.series.slice(0, index).filter((other) => !isReplaced(other)),
    ...read.series,
    ...draft.series.slice(index + 1).filter((other) => !isReplaced(other)),
  ];
  const readIds = new Set(read.series.map((readSeries) => readSeries.id));
  const others = series.filter(
    (other): other is BuiltSeries =>
      other.kind === "built" && !readIds.has(other.id),
  );
  const [first] = read.series;
  // the series was broken out: the last columns of its query still are what it's broken out by
  const previousSplitCount = draft.splits.filter(
    (split) => split.seriesId === seriesId,
  ).length;
  const { groupingColumns, splitColumns } = splitReadColumns(
    read.columns,
    previousSplitCount,
  );
  const splits = [
    ...draft.splits.filter((split) => !seriesIds.includes(split.seriesId)),
    ...read.series.flatMap((readSeries) => toSplits(readSeries, splitColumns)),
  ];

  const breakouts = draft.breakouts.map((breakout, breakoutIndex) => {
    const columns = Object.fromEntries(
      Object.entries(breakout.columns).filter(
        ([id]) => !seriesIds.includes(id),
      ),
    );
    read.series.forEach((readSeries) => {
      columns[readSeries.id] = groupingColumns[breakoutIndex] ?? null;
    });
    return { ...breakout, columns };
  });
  // a grouping the query adds is matched against the other series
  groupingColumns.slice(draft.breakouts.length).forEach((column) => {
    if (column == null || first == null) {
      return;
    }
    const columns: BreakoutDraft["columns"] = {};
    read.series.forEach((readSeries) => {
      columns[readSeries.id] = column;
    });
    others.forEach((other) => {
      columns[other.id] = guessColumn(other, first, column);
    });
    breakouts.push({ id: createDraftId("breakout"), columns });
  });

  return {
    draft: {
      series,
      // a grouping that no series uses any more goes away
      breakouts: breakouts.filter((breakout) =>
        Object.values(breakout.columns).some((column) => column != null),
      ),
      splits,
      view: {
        unit: read.unit ?? draft.view.unit,
        range: read.range ?? "all",
      },
    },
    seriesIds: read.series.map((readSeries) => readSeries.id),
  };
}
