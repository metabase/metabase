import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Card, CardId } from "metabase-types/api";

import {
  generateAdhocCardId,
  getSourceTableOrCardId,
  toLegacyTableId,
} from "./adhoc-card";
import {
  type BreakoutDraft,
  type CardDraft,
  DEFAULT_VIEW,
  type SeriesDraft,
  type TimeUnit,
  findMetricValue,
  isTimeUnit,
} from "./card-draft";
import {
  type SummarySession,
  getSummarySession,
} from "./summary/summary-session";
import type { SummaryBase, SummaryDefinition } from "./summary/types";
import {
  addCountValue,
  addExpressionValue,
  addMetricValue,
  changeValueOperator,
  dropOnWell,
  getAvailableMetrics,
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

/** `definition` with the value that `clause` stands for: the count, a column, a metric or a formula. */
function withAggregation(
  base: SummaryBase,
  definition: SummaryDefinition,
  query: Lib.Query,
  clause: Lib.AggregationClause,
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
  const metric = getAvailableMetrics(base, "").find(
    (metric) =>
      Lib.displayInfo(base.query, base.stageIndex, metric).displayName ===
      displayName,
  );
  if (metric != null) {
    return addMetricValue(base, definition, metric);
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
    (definition, clause) => withAggregation(base, definition, query, clause),
    withBreakouts,
  );

  return { sourceQuestion, base, definition, outputFilters };
}

const isLinked = (card: Card, linkedCardIds: readonly CardId[]) =>
  linkedCardIds.includes(card.id);

/**
 * Reads a card's series and groupings back from the questions on it. Each thing a question
 * measures becomes a series, and the questions' groupings are lined up by position: the first
 * grouping of every question is the card's first grouping, and so on. The dates shown aren't
 * read back: a range picked before is part of each series' own data by then.
 */
export function restoreCardDraft(
  cards: Card[],
  linkedCardIds: readonly CardId[],
  buildQuestion: (card: Card) => Question,
): CardDraft {
  const series: SeriesDraft[] = [];
  const breakouts: BreakoutDraft[] = [];
  // the card's time unit is the one of the first date grouping found
  let unit: TimeUnit | undefined;

  cards.forEach((card) => {
    if (isLinked(card, linkedCardIds)) {
      series.push({
        kind: "linked",
        id: `card-${card.id}`,
        cardId: card.id,
        card,
      });
      return;
    }
    const question = buildQuestion(card);
    const session = restoreSummarySession(question);
    const { base, definition, sourceQuestion } = session;
    const sourceId = getSourceTableOrCardId(base.query);
    const sourceTable =
      sourceId == null
        ? null
        : Lib.tableOrCardMetadata(base.query, toLegacyTableId(sourceId));
    const sourceName =
      sourceTable == null
        ? card.name
        : Lib.displayInfo(base.query, base.stageIndex, sourceTable).displayName;
    // A saved metric becomes a new series that uses it, as when it is picked
    // in "Add series". Its card gets a new id, so a save makes a question
    // and doesn't change the metric.
    const isMetric = card.type === "metric";
    const metricValue = isMetric ? findMetricValue(base, card.name) : null;
    const values =
      metricValue != null
        ? [metricValue]
        : definition.values.length > 0
          ? definition.values
          : [null];
    const columns = [...definition.rows, ...definition.columns].map(
      (dimension) => ("column" in dimension ? dimension.column : null),
    );

    columns.forEach((column) => {
      const bucket = column == null ? null : Lib.temporalBucket(column);
      const shortName =
        bucket == null
          ? null
          : Lib.displayInfo(base.query, base.stageIndex, bucket).shortName;
      if (unit == null && isTimeUnit(shortName)) {
        unit = shortName;
      }
    });

    values.forEach((value, valueIndex) => {
      const seriesId = `card-${card.id}-${valueIndex}`;
      series.push({
        kind: "built",
        id: seriesId,
        // a question that measures several things is split: the first keeps the question
        cardId: valueIndex === 0 && !isMetric ? card.id : generateAdhocCardId(),
        sourceQuestion,
        base,
        sourceName,
        value,
      });
      columns.forEach((column, columnIndex) => {
        const breakout = breakouts[columnIndex] ?? {
          id: `breakout-${columnIndex}`,
          columns: {},
        };
        breakouts[columnIndex] = {
          ...breakout,
          columns: { ...breakout.columns, [seriesId]: column },
        };
      });
    });
  });

  return {
    series,
    breakouts,
    view: { ...DEFAULT_VIEW, unit: unit ?? DEFAULT_VIEW.unit },
  };
}
