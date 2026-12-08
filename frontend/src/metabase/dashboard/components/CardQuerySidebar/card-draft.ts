import { t } from "ttag";

import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Card, CardId } from "metabase-types/api";

import { getSourceTableOrCardId } from "./adhoc-card";
import {
  type SummarySession,
  getSummaryQuestion,
} from "./summary/summary-session";
import type {
  SummaryBase,
  SummaryDefinition,
  SummaryValue,
} from "./summary/types";
import {
  addCountValue,
  addMeasureValue,
  addMetricValue,
  buildSummaryQuery,
  changeValueOperator,
  dropOnWell,
  getAvailableMeasures,
  getAvailableMetrics,
  getColumnOperatorOptions,
  getItemKey,
  getItemLabels,
  getMeasureLabel,
  getMetricLabel,
  getSavedAggregationId,
} from "./summary/utils";

/*
 * PROTOTYPE: a dashboard card as a list of series that share one list of groupings.
 *
 * Each series is its own query: one thing to measure, on its own table. A grouping ("by month")
 * stores, for every series, which of that series' columns it uses, because the series can come
 * from different tables. A series with no column for a grouping stays off the chart.
 */

/** A series built here: a metric, a measure or a new aggregation on a table. */
export type BuiltSeries = {
  kind: "built";
  id: string;
  cardId: CardId;
  /** The table's rows, as a question: what the series is measured on. */
  sourceQuestion: Question;
  base: SummaryBase;
  sourceName: string;
  /** What the series measures; `null` until it's picked. */
  value: SummaryValue | null;
  /**
   * The card on the dashboard that the series was read back from, when the series has a new
   * card id (a saved metric). The series shows that card's color until it is applied.
   */
  restoredFromCardId?: CardId;
};

/** A saved question shown as it is. The card can't change what it measures or groups by. */
export type LinkedSeries = {
  kind: "linked";
  id: string;
  cardId: CardId;
  card: Card;
};

export type SeriesDraft = BuiltSeries | LinkedSeries;

export type BreakoutDraft = {
  id: string;
  /** Per built series, by its id: the column the series is grouped by, or `null` for no match. */
  columns: Record<string, Lib.ColumnMetadata | null>;
};

export const TIME_UNITS = ["day", "week", "month", "quarter", "year"] as const;
export type TimeUnit = (typeof TIME_UNITS)[number];

export const TIME_RANGES = [
  "all",
  "past-30-days",
  "past-3-months",
  "past-12-months",
  "this-year",
] as const;
export type TimeRange = (typeof TIME_RANGES)[number];

/**
 * How the card looks at time, for every series at once: the unit of the time grouping and the
 * dates shown. A linked question keeps its own.
 */
export type CardView = { unit: TimeUnit; range: TimeRange };

export type CardDraft = {
  series: SeriesDraft[];
  breakouts: BreakoutDraft[];
  view: CardView;
};

export const DEFAULT_VIEW: CardView = { unit: "month", range: "all" };

export const EMPTY_DRAFT: CardDraft = {
  series: [],
  breakouts: [],
  view: DEFAULT_VIEW,
};

export const isTimeUnit = (value: unknown): value is TimeUnit =>
  TIME_UNITS.some((unit) => unit === value);

export const isTimeRange = (value: unknown): value is TimeRange =>
  TIME_RANGES.some((range) => range === value);

const EMPTY_DEFINITION: SummaryDefinition = {
  rows: [],
  columns: [],
  values: [],
};

let nextId = 1;
export const createDraftId = (prefix: string) => `${prefix}-${nextId++}`;

export const isBuiltSeries = (series: SeriesDraft): series is BuiltSeries =>
  series.kind === "built";

// ── what a series measures ──

export type ValueChoice = { key: string; label: string; value: SummaryValue };

function getFirstValue(definition: SummaryDefinition) {
  return definition.values[0] ?? null;
}

/** Everything a series on this table can measure: a count, the table's metrics and measures, its columns. */
export function getValueChoices(base: SummaryBase): ValueChoice[] {
  const { query, stageIndex } = base;
  const choices: ValueChoice[] = [];
  const count = getFirstValue(addCountValue(EMPTY_DEFINITION));
  if (count != null) {
    choices.push({ key: "count", label: t`Count of rows`, value: count });
  }
  getAvailableMetrics(base, "").forEach((metric) => {
    const value = getFirstValue(addMetricValue(base, EMPTY_DEFINITION, metric));
    if (value != null) {
      choices.push({
        key: `metric:${getItemKey(base, metric)}`,
        label: getMetricLabel(base, metric),
        value,
      });
    }
  });
  getAvailableMeasures(base).forEach((measure) => {
    const value = getFirstValue(
      addMeasureValue(base, EMPTY_DEFINITION, measure),
    );
    if (value != null) {
      choices.push({
        key: `measure:${getItemKey(base, measure)}`,
        label: getMeasureLabel(base, measure),
        value,
      });
    }
  });
  Lib.breakoutableColumns(query, stageIndex)
    .filter((column) => getColumnOperatorOptions(base, column).length > 0)
    .forEach((column) => {
      const value = getFirstValue(
        dropOnWell(
          base,
          EMPTY_DEFINITION,
          { kind: "column", column, label: "" },
          "values",
        ),
      );
      if (value != null) {
        choices.push({
          key: `column:${getItemKey(base, column)}`,
          label: getColumnName(base, column),
          value,
        });
      }
    });
  return choices;
}

/** The key, among `getValueChoices`, of what the series measures now. */
export function getValueChoiceKey(base: SummaryBase, value: SummaryValue) {
  switch (value.type) {
    case "count":
      return "count";
    case "metric":
      return `metric:${getItemKey(base, value.metric)}`;
    case "measure":
      return `measure:${getItemKey(base, value.measure)}`;
    case "column":
      return `column:${getItemKey(base, value.column)}`;
    case "expression":
      return null;
  }
}

/** The same column measured another way ("sum", "average"…). */
export function withOperator(value: SummaryValue, operatorShortName: string) {
  const definition = { ...EMPTY_DEFINITION, values: [value] };
  return (
    getFirstValue(
      changeValueOperator(definition, value.id, operatorShortName),
    ) ?? value
  );
}

/** The metric with the id, as a value, when the table has it. */
export function findMetricValue(base: SummaryBase, metricId: number) {
  const metric = getAvailableMetrics(base, "").find(
    (metric) => getSavedAggregationId(base, metric) === metricId,
  );
  return metric == null
    ? null
    : getFirstValue(addMetricValue(base, EMPTY_DEFINITION, metric));
}

/** The measure with the id, as a value, when the table has it. */
export function findMeasureValue(base: SummaryBase, measureId: number) {
  const measure = getAvailableMeasures(base).find(
    (measure) => getSavedAggregationId(base, measure) === measureId,
  );
  return measure == null
    ? null
    : getFirstValue(addMeasureValue(base, EMPTY_DEFINITION, measure));
}

/** A count of the table's rows: what a new series on a table measures at first. */
export function getCountValue() {
  return getFirstValue(addCountValue(EMPTY_DEFINITION));
}

export type OperatorChoice = {
  shortName: string;
  label: string;
  requiresColumn: boolean;
};

/** The ways to summarize: "Count of rows", and the ones that need a column ("Sum of …"). */
export function getOperatorChoices({
  query,
  stageIndex,
}: SummaryBase): OperatorChoice[] {
  return Lib.availableAggregationOperators(query, stageIndex)
    .map((operator) => Lib.displayInfo(query, stageIndex, operator))
    .filter((info) => info.requiresColumn || info.shortName === "count")
    .map((info) => ({
      shortName: info.shortName,
      label: info.displayName,
      requiresColumn: info.requiresColumn,
    }));
}

/** The short name of how the series is summarized now, e.g. "count" or "sum". */
export function getOperatorShortName(value: SummaryValue | null) {
  if (value?.type === "count") {
    return "count";
  }
  return value?.type === "column" ? value.operatorShortName : null;
}

const canSummarize = (
  base: SummaryBase,
  column: Lib.ColumnMetadata,
  operatorShortName: string,
) =>
  getColumnOperatorOptions(base, column).some(
    (option) => option.shortName === operatorShortName,
  );

/** The columns that can be summarized with the operator; with `null`, in any way at all. */
export function getOperatorColumns(
  base: SummaryBase,
  operatorShortName: string | null,
) {
  return Lib.breakoutableColumns(base.query, base.stageIndex).filter((column) =>
    operatorShortName == null
      ? getColumnOperatorOptions(base, column).length > 0
      : canSummarize(base, column, operatorShortName),
  );
}

/** A column summarized with the operator, or the column's usual one when it can't use it. */
export function getColumnValue(
  base: SummaryBase,
  column: Lib.ColumnMetadata,
  operatorShortName: string | null,
) {
  const value = getFirstValue(
    dropOnWell(
      base,
      EMPTY_DEFINITION,
      { kind: "column", column, label: "" },
      "values",
    ),
  );
  return value != null &&
    operatorShortName != null &&
    canSummarize(base, column, operatorShortName)
    ? withOperator(value, operatorShortName)
    : value;
}

/** Whether the column the series summarizes can also be summarized with the operator. */
export function canUseOperator(
  base: SummaryBase,
  value: SummaryValue | null,
  operatorShortName: string,
) {
  return (
    value?.type === "column" &&
    canSummarize(base, value.column, operatorShortName)
  );
}

// ── columns and matching ──

/** A column's name with the table it comes from, e.g. "Product → Category". */
export function getColumnName(
  { query, stageIndex }: SummaryBase,
  column: Lib.ColumnMetadata,
) {
  const info = Lib.displayInfo(query, stageIndex, column);
  return info.longDisplayName || info.displayName;
}

export function getGroupingColumns({ query, stageIndex }: SummaryBase) {
  return Lib.breakoutableColumns(query, stageIndex);
}

function getSourceId(series: BuiltSeries) {
  return getSourceTableOrCardId(series.base.query);
}

/**
 * The column of `series` that most likely means the same as `column` of `reference`. The same
 * table gives the same column. Another table gives a column with the same name and, for dates,
 * else its first date column. `null` when nothing fits: the user picks.
 */
export function guessColumn(
  series: BuiltSeries,
  reference: BuiltSeries,
  column: Lib.ColumnMetadata,
): Lib.ColumnMetadata | null {
  const { query, stageIndex } = series.base;
  const candidates = getGroupingColumns(series.base);
  if (getSourceId(series) === getSourceId(reference)) {
    return Lib.findMatchingColumn(query, stageIndex, column, candidates);
  }
  const isDate = Lib.isTemporal(column);
  const sameKind = candidates.filter(
    (candidate) => Lib.isTemporal(candidate) === isDate,
  );
  const name = getColumnName(reference.base, column);
  const sameName = sameKind.find(
    (candidate) => getColumnName(series.base, candidate) === name,
  );
  return sameName ?? (isDate ? (sameKind[0] ?? null) : null);
}

// ── a series as a query ──

function getSeriesDefinition(
  series: BuiltSeries,
  breakouts: BreakoutDraft[],
): SummaryDefinition | null {
  if (series.value == null) {
    return null;
  }
  return breakouts.reduce<SummaryDefinition | null>(
    (definition, breakout) => {
      const column = breakout.columns[series.id];
      return definition == null || column == null
        ? null
        : dropOnWell(
            series.base,
            definition,
            { kind: "column", column, label: "" },
            "columns",
          );
    },
    { ...EMPTY_DEFINITION, values: [series.value] },
  );
}

/**
 * The question a built series shows on the chart. `null` while the series can't be on the chart:
 * nothing to measure yet, or no column for one of the groupings.
 */
export function getSeriesQuestion(
  series: BuiltSeries,
  breakouts: BreakoutDraft[],
  view: CardView = DEFAULT_VIEW,
): Question | null {
  const definition = getSeriesDefinition(series, breakouts);
  if (definition == null) {
    return null;
  }
  const session: SummarySession = {
    sourceQuestion: series.sourceQuestion,
    base: series.base,
    definition,
    outputFilters: [],
  };
  const question = getSummaryQuestion(session);
  return question == null
    ? null
    : question.setQuery(
        withView(
          question.query(),
          series,
          getTimeColumn(breakouts, series),
          view,
        ),
      );
}

/** The series' column for the card's time grouping, if the card has one. */
function getTimeColumn(breakouts: BreakoutDraft[], series: BuiltSeries) {
  return (
    breakouts
      .map((breakout) => breakout.columns[series.id])
      .find((column) => column != null && Lib.isTemporal(column)) ?? null
  );
}

const RANGE_FILTERS: Record<
  Exclude<TimeRange, "all">,
  { value: number; unit: "day" | "month" | "year" }
> = {
  "past-30-days": { value: -30, unit: "day" },
  "past-3-months": { value: -3, unit: "month" },
  "past-12-months": { value: -12, unit: "month" },
  // 0 stands for the current one: "this year"
  "this-year": { value: 0, unit: "year" },
};

/**
 * The dates-shown filter that [[withView]] put on a series' query, read back with the range it
 * stands for. `null` when the query has no such filter.
 */
export function findRangeFilter(query: Lib.Query, stageIndex: number) {
  for (const clause of Lib.filters(query, stageIndex)) {
    const parts = Lib.relativeDateFilterParts(query, stageIndex, clause);
    if (parts == null || parts.offsetValue != null) {
      continue;
    }
    const range = TIME_RANGES.find((range) => {
      const filter = range === "all" ? null : RANGE_FILTERS[range];
      return (
        filter != null &&
        filter.value === parts.value &&
        filter.unit === parts.unit
      );
    });
    if (range != null) {
      return { range, clause };
    }
  }
  return null;
}

/** The series' query with the card's time unit on its date groupings, and only the dates shown. */
function withView(
  summaryQuery: Lib.Query,
  { base: { stageIndex } }: BuiltSeries,
  timeColumn: Lib.ColumnMetadata | null,
  view: CardView,
) {
  let query = summaryQuery;
  Lib.breakouts(summaryQuery, stageIndex).forEach((clause) => {
    const column = Lib.breakoutColumn(query, stageIndex, clause);
    if (
      column == null ||
      !Lib.isTemporalBucketable(query, stageIndex, column)
    ) {
      return;
    }
    const bucket = Lib.availableTemporalBuckets(query, stageIndex, column).find(
      (bucket) =>
        Lib.displayInfo(query, stageIndex, bucket).shortName === view.unit,
    );
    if (bucket != null) {
      query = Lib.replaceClause(
        query,
        stageIndex,
        clause,
        Lib.withTemporalBucket(column, bucket),
      );
    }
  });
  if (timeColumn != null && view.range !== "all") {
    query = Lib.filter(
      query,
      stageIndex,
      Lib.relativeDateFilterClause({
        column: timeColumn,
        ...RANGE_FILTERS[view.range],
        offsetUnit: null,
        offsetValue: null,
        options: {},
      }),
    );
  }
  return query;
}

export function getSeriesLabel(series: SeriesDraft) {
  if (series.kind === "linked") {
    return series.card.name;
  }
  if (series.value == null) {
    return t`New series`;
  }
  const definition = { ...EMPTY_DEFINITION, values: [series.value] };
  const labels = getItemLabels(
    series.base,
    definition,
    buildSummaryQuery(series.base, definition),
  );
  return labels.get(series.value.id) ?? t`New series`;
}

/** The groupings a built series has no column for. */
export function getUnmatchedBreakouts(
  series: BuiltSeries,
  breakouts: BreakoutDraft[],
) {
  return breakouts.filter((breakout) => breakout.columns[series.id] == null);
}

/**
 * A grouping's name. Dates are "Time" whatever each series calls its column; anything else is
 * named after the column of the first series that has one.
 */
export function getBreakoutLabel(draft: CardDraft, breakout: BreakoutDraft) {
  const reference = findReference(draft, breakout);
  if (reference == null) {
    return t`Grouping`;
  }
  return Lib.isTemporal(reference.column)
    ? t`Time`
    : getColumnName(reference.series.base, reference.column);
}

export function hasTimeBreakout(draft: CardDraft) {
  return draft.breakouts.some((breakout) => {
    const reference = findReference(draft, breakout);
    return reference != null && Lib.isTemporal(reference.column);
  });
}

// ── changes ──

function findReference(draft: CardDraft, breakout: BreakoutDraft) {
  for (const series of draft.series.filter(isBuiltSeries)) {
    const column = breakout.columns[series.id];
    if (column != null) {
      return { series, column };
    }
  }
  return null;
}

/** Adds a series, matched against the groupings the card already has. */
export function addSeries(draft: CardDraft, series: SeriesDraft): CardDraft {
  if (series.kind === "linked") {
    return { ...draft, series: [...draft.series, series] };
  }
  return {
    ...draft,
    series: [...draft.series, series],
    breakouts: draft.breakouts.map((breakout) => {
      const reference = findReference(draft, breakout);
      const column =
        reference == null
          ? null
          : guessColumn(series, reference.series, reference.column);
      return {
        ...breakout,
        columns: { ...breakout.columns, [series.id]: column },
      };
    }),
  };
}

export function removeSeries(draft: CardDraft, seriesId: string): CardDraft {
  return {
    ...draft,
    series: draft.series.filter((series) => series.id !== seriesId),
    breakouts: draft.breakouts.map((breakout) => {
      const { [seriesId]: _removed, ...columns } = breakout.columns;
      return { ...breakout, columns };
    }),
  };
}

export function setSeriesValue(
  draft: CardDraft,
  seriesId: string,
  value: SummaryValue,
): CardDraft {
  return {
    ...draft,
    series: draft.series.map((series) =>
      series.id === seriesId && series.kind === "built"
        ? { ...series, value }
        : series,
    ),
  };
}

/** Adds a grouping picked on one series, matched against every other series. */
export function addBreakout(
  draft: CardDraft,
  reference: BuiltSeries,
  column: Lib.ColumnMetadata,
): CardDraft {
  const columns = Object.fromEntries(
    draft.series
      .filter(isBuiltSeries)
      .map((series) => [
        series.id,
        series.id === reference.id
          ? column
          : guessColumn(series, reference, column),
      ]),
  );
  return {
    ...draft,
    breakouts: [...draft.breakouts, { id: createDraftId("breakout"), columns }],
  };
}

export function removeBreakout(
  draft: CardDraft,
  breakoutId: string,
): CardDraft {
  return {
    ...draft,
    breakouts: draft.breakouts.filter((breakout) => breakout.id !== breakoutId),
  };
}

export function setBreakoutColumn(
  draft: CardDraft,
  breakoutId: string,
  seriesId: string,
  column: Lib.ColumnMetadata | null,
): CardDraft {
  return {
    ...draft,
    breakouts: draft.breakouts.map((breakout) =>
      breakout.id === breakoutId
        ? { ...breakout, columns: { ...breakout.columns, [seriesId]: column } }
        : breakout,
    ),
  };
}

export function setView(
  draft: CardDraft,
  change: Partial<CardView>,
): CardDraft {
  return { ...draft, view: { ...draft.view, ...change } };
}
