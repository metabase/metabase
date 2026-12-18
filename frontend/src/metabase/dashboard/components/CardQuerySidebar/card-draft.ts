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

/** A saved question that a series was copied from. */
export type OriginQuestion = { id: CardId; name: string };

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
  /** The saved question that the series was copied from, if it was and isn't edited since */
  originQuestion?: OriginQuestion;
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

/**
 * PROTOTYPE (Version B): what one series is broken out by, under "Break out by". Unlike a
 * grouping, it is the series' own: the other series aren't matched against it. On the chart it
 * splits the series into one line or set of bars per value, named in the legend.
 */
export type SplitDraft = {
  id: string;
  seriesId: string;
  column: Lib.ColumnMetadata;
};

export const TIME_UNITS = [
  "minute",
  "hour",
  "day",
  "week",
  "month",
  "quarter",
  "year",
] as const;
export type TimeUnit = (typeof TIME_UNITS)[number];

export const TIME_RANGES = [
  "all",
  "today",
  "yesterday",
  "previous-week",
  "previous-7-days",
  "previous-30-days",
  "previous-month",
  "previous-3-months",
  "previous-12-months",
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
  splits: SplitDraft[];
  view: CardView;
};

export const DEFAULT_VIEW: CardView = { unit: "month", range: "all" };

export const EMPTY_DRAFT: CardDraft = {
  series: [],
  breakouts: [],
  splits: [],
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

/**
 * A column's name with the table it comes from, e.g. "Product → Category". A date has no time
 * unit in its name ("Created At", not "Created At: Month"): the unit is the card's.
 */
export function getColumnName(
  { query, stageIndex }: SummaryBase,
  column: Lib.ColumnMetadata,
) {
  const info = Lib.displayInfo(
    query,
    stageIndex,
    Lib.withTemporalBucket(column, null),
  );
  return info.longDisplayName || info.displayName;
}

export function getGroupingColumns({ query, stageIndex }: SummaryBase) {
  return Lib.breakoutableColumns(query, stageIndex);
}

function getSourceId(series: BuiltSeries) {
  return getSourceTableOrCardId(series.base.query);
}

// ── what kind of column a grouping is ──

/**
 * The kinds of column a grouping can be about, as in the metrics viewer (see
 * `metabase/common/metrics/utils/dimension-types`), with its "geo" split into what it holds.
 * "other" is a column that is none of them, e.g. an id.
 */
export type DimensionType =
  | "time"
  | "country"
  | "state"
  | "category"
  | "boolean"
  | "number"
  | "other";

export function getDimensionType(column: Lib.ColumnMetadata): DimensionType {
  if (Lib.isDateOrDateTime(column)) {
    return "time";
  }
  if (Lib.isCountry(column)) {
    return "country";
  }
  if (Lib.isState(column)) {
    return "state";
  }
  const isText = Lib.isCategory(column) || Lib.isStringOrStringLike(column);
  if (isText && !Lib.isBoolean(column) && !Lib.isID(column)) {
    return "category";
  }
  if (Lib.isBoolean(column)) {
    return "boolean";
  }
  if (Lib.isNumeric(column) && !Lib.isID(column) && !Lib.isCoordinate(column)) {
    return "number";
  }
  return "other";
}

/** The columns of a series that a grouping about `type` of column can use. */
export function getColumnsOfType(series: BuiltSeries, type: DimensionType) {
  return getGroupingColumns(series.base).filter(
    (column) => getDimensionType(column) === type,
  );
}

const getShortColumnName = (
  { query, stageIndex }: SummaryBase,
  column: Lib.ColumnMetadata,
) => Lib.displayInfo(query, stageIndex, column).displayName;

/**
 * The column of `series` that most likely means the same as `column` of `reference`. The same
 * table gives the same column. Another table gives a column of the same kind: the one with the
 * same name, with or without the table it's joined from; else its first date column for dates;
 * else its only column of that kind. `null` when nothing fits: the user picks.
 */
export function guessColumn(
  series: BuiltSeries,
  reference: BuiltSeries,
  column: Lib.ColumnMetadata,
): Lib.ColumnMetadata | null {
  const { query, stageIndex } = series.base;
  if (getSourceId(series) === getSourceId(reference)) {
    return Lib.findMatchingColumn(
      query,
      stageIndex,
      column,
      getGroupingColumns(series.base),
    );
  }
  const type = getDimensionType(column);
  const sameKind = getColumnsOfType(series, type);
  const name = getColumnName(reference.base, column);
  const shortName = getShortColumnName(reference.base, column);
  const sameName =
    sameKind.find(
      (candidate) => getColumnName(series.base, candidate) === name,
    ) ??
    sameKind.find(
      (candidate) => getShortColumnName(series.base, candidate) === shortName,
    );
  if (sameName != null) {
    return sameName;
  }
  if (type === "time") {
    return sameKind[0] ?? null;
  }
  if (type === "other") {
    return null;
  }
  // a text column is a likelier match when it's marked as a category
  const likely =
    type === "category"
      ? sameKind.filter((candidate) => Lib.isCategory(candidate))
      : sameKind;
  return likely.length === 1 ? likely[0] : null;
}

// ── a series as a query ──

function getSeriesDefinition(
  series: BuiltSeries,
  breakouts: BreakoutDraft[],
  splits: SplitDraft[],
): SummaryDefinition | null {
  if (series.value == null) {
    return null;
  }
  // the groupings come first: reading a card back tells the two apart by position
  const columns = [
    ...breakouts.map((breakout) => breakout.columns[series.id]),
    ...getSeriesSplits(splits, series.id).map((split) => split.column),
  ];
  return columns.reduce<SummaryDefinition | null>(
    (definition, column) =>
      definition == null || column == null
        ? null
        : dropOnWell(
            series.base,
            definition,
            { kind: "column", column, label: "" },
            "columns",
          ),
    { ...EMPTY_DEFINITION, values: [series.value] },
  );
}

export const getSeriesSplits = (splits: SplitDraft[], seriesId: string) =>
  splits.filter((split) => split.seriesId === seriesId);

/**
 * The question a built series shows on the chart. `null` while the series can't be on the chart:
 * nothing to measure yet, or no column for one of the groupings.
 */
export function getSeriesQuestion(
  series: BuiltSeries,
  breakouts: BreakoutDraft[],
  view: CardView = DEFAULT_VIEW,
  splits: SplitDraft[] = [],
): Question | null {
  const definition = getSeriesDefinition(series, breakouts, splits);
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
  { value: number; unit: "day" | "week" | "month" }
> = {
  // 0 stands for the current one
  today: { value: 0, unit: "day" },
  yesterday: { value: -1, unit: "day" },
  "previous-week": { value: -1, unit: "week" },
  "previous-7-days": { value: -7, unit: "day" },
  "previous-30-days": { value: -30, unit: "day" },
  "previous-month": { value: -1, unit: "month" },
  "previous-3-months": { value: -3, unit: "month" },
  "previous-12-months": { value: -12, unit: "month" },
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

/** The kind of column a grouping is about: the kind of the first series' column. */
export function getBreakoutType(
  draft: CardDraft,
  breakout: BreakoutDraft,
): DimensionType {
  const reference = findReference(draft, breakout);
  return reference == null ? "other" : getDimensionType(reference.column);
}

/** A column's kind as a name ("Time", "State"); the column's own name when it is no kind. */
export function getColumnKindLabel(
  base: SummaryBase,
  column: Lib.ColumnMetadata,
) {
  const type = getDimensionType(column);
  return type === "other"
    ? getColumnName(base, column)
    : getDimensionTypeLabel(type);
}

function getDimensionTypeLabel(type: Exclude<DimensionType, "other">) {
  switch (type) {
    case "time":
      return t`Time`;
    case "country":
      return t`Country`;
    case "state":
      return t`State`;
    case "category":
      return t`Category`;
    case "boolean":
      return t`Boolean`;
    case "number":
      return t`Number`;
  }
}

/**
 * A grouping's name: the kind of its columns ("Time", "Category"), whatever each series calls its
 * own. A grouping by any other column is named after the column of the first series that has one.
 */
export function getBreakoutLabel(draft: CardDraft, breakout: BreakoutDraft) {
  const reference = findReference(draft, breakout);
  if (reference == null) {
    return t`Grouping`;
  }
  const type = getDimensionType(reference.column);
  return type === "other"
    ? getColumnName(reference.series.base, reference.column)
    : getDimensionTypeLabel(type);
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

/** What a metric is grouped by when nothing else says so, with the time unit when it is a date. */
export type DefaultGrouping = {
  column: Lib.ColumnMetadata;
  unit: TimeUnit | undefined;
};

/**
 * Adds a metric. The first thing on a card comes grouped as the metric is by default; a card
 * that shows something already keeps its groupings.
 */
export function addMetricSeries(
  draft: CardDraft,
  series: BuiltSeries,
  defaultGrouping: DefaultGrouping | null,
): CardDraft {
  const added = addSeries(draft, series);
  const isFirst = draft.series.length === 0 && draft.breakouts.length === 0;
  if (!isFirst || defaultGrouping == null) {
    return added;
  }
  const grouped = addBreakout(added, series, defaultGrouping.column);
  return {
    ...grouped,
    view: { ...grouped.view, unit: defaultGrouping.unit ?? grouped.view.unit },
  };
}

export function removeSeries(draft: CardDraft, seriesId: string): CardDraft {
  return {
    ...draft,
    series: draft.series.filter((series) => series.id !== seriesId),
    splits: draft.splits.filter((split) => split.seriesId !== seriesId),
    // a grouping that no series uses any more goes away
    breakouts: draft.breakouts
      .map((breakout) => {
        const { [seriesId]: _removed, ...columns } = breakout.columns;
        return { ...breakout, columns };
      })
      .filter(hasColumn),
  };
}

const hasColumn = (breakout: BreakoutDraft) =>
  Object.values(breakout.columns).some((column) => column != null);

/**
 * Adds the series that a saved question measures, with the columns the question groups by. Each
 * of those columns joins the card's grouping of the same kind, and one that has none becomes a new
 * grouping, matched against the other series. For the card's other groupings, the question's
 * series are matched as in [[addSeries]].
 */
export function addQuestionSeries(
  draft: CardDraft,
  added: BuiltSeries[],
  questionColumns: Lib.ColumnMetadata[],
): CardDraft {
  const [first] = added;
  if (first == null) {
    return draft;
  }
  const forAdded = (column: Lib.ColumnMetadata | null) =>
    Object.fromEntries(added.map((series) => [series.id, column]));
  const unplaced = [...questionColumns];
  const takeColumnOfType = (type: DimensionType) => {
    const index =
      type === "other"
        ? -1
        : unplaced.findIndex((column) => getDimensionType(column) === type);
    return index < 0 ? null : unplaced.splice(index, 1)[0];
  };

  const breakouts = draft.breakouts.map((breakout) => {
    const reference = findReference(draft, breakout);
    const column =
      reference == null
        ? null
        : (takeColumnOfType(getDimensionType(reference.column)) ??
          guessColumn(first, reference.series, reference.column));
    return {
      ...breakout,
      columns: { ...breakout.columns, ...forAdded(column) },
    };
  });
  const newBreakouts = unplaced.map((column) => ({
    id: createDraftId("breakout"),
    columns: {
      ...Object.fromEntries(
        draft.series
          .filter(isBuiltSeries)
          .map((series) => [series.id, guessColumn(series, first, column)]),
      ),
      ...forAdded(column),
    },
  }));

  return {
    ...draft,
    series: [...draft.series, ...added],
    breakouts: [...breakouts, ...newBreakouts],
  };
}

export type GroupingChoice = {
  key: string;
  label: string;
  type: DimensionType;
  series: BuiltSeries;
  column: Lib.ColumnMetadata;
};

/**
 * The columns a new grouping can start from: the columns of every series, where columns with the
 * same name are one choice, the one of the first series that has it.
 */
export function getGroupingChoices(draft: CardDraft): GroupingChoice[] {
  const choices = new Map<string, GroupingChoice>();
  draft.series.filter(isBuiltSeries).forEach((series) =>
    getGroupingColumns(series.base).forEach((column) => {
      const label = getColumnName(series.base, column);
      if (!choices.has(label)) {
        choices.set(label, {
          key: label,
          label,
          type: getDimensionType(column),
          series,
          column,
        });
      }
    }),
  );
  return [...choices.values()];
}

// ── segments ──

/** A segment that filters a series, with the position of its filter in the series' query. */
export type AppliedSegment = {
  segment: Lib.SegmentMetadata;
  name: string;
  filterIndex: number;
};

/** The segments of the series' table: the ones it is filtered by, and the ones it isn't yet. */
export function getSeriesSegments({
  base: { query, stageIndex },
}: BuiltSeries) {
  const applied: AppliedSegment[] = [];
  const available: { segment: Lib.SegmentMetadata; name: string }[] = [];
  Lib.availableSegments(query, stageIndex).forEach((segment) => {
    const { displayName, filterPositions } = Lib.displayInfo(
      query,
      stageIndex,
      segment,
    );
    const [filterIndex] = filterPositions ?? [];
    if (filterIndex != null) {
      applied.push({ segment, name: displayName, filterIndex });
    } else {
      available.push({ segment, name: displayName });
    }
  });
  return { applied, available };
}

function withSeriesQuery(
  draft: CardDraft,
  seriesId: string,
  getQuery: (series: BuiltSeries) => Lib.Query,
): CardDraft {
  return {
    ...draft,
    series: draft.series.map((series) => {
      if (series.id !== seriesId || series.kind !== "built") {
        return series;
      }
      const query = getQuery(series);
      return {
        ...series,
        base: { ...series.base, query },
        sourceQuestion: series.sourceQuestion.setQuery(query),
      };
    }),
  };
}

/** Filters a series by a segment of its table. */
export function addSeriesSegment(
  draft: CardDraft,
  seriesId: string,
  segment: Lib.SegmentMetadata,
): CardDraft {
  return withSeriesQuery(draft, seriesId, ({ base }) =>
    Lib.filter(base.query, base.stageIndex, segment),
  );
}

/** Stops filtering a series by a segment. */
export function removeSeriesSegment(
  draft: CardDraft,
  seriesId: string,
  filterIndex: number,
): CardDraft {
  return withSeriesQuery(draft, seriesId, ({ base }) => {
    const clause = Lib.filters(base.query, base.stageIndex)[filterIndex];
    return clause == null
      ? base.query
      : Lib.removeClause(base.query, base.stageIndex, clause);
  });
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

/**
 * PROTOTYPE ("Drop confirmation"): the grouping on the chart's x-axis, which is the card's first
 * grouping, as its key among [[getGroupingChoices]]. `null` for a card with no grouping.
 */
export function getXAxisChoiceKey(draft: CardDraft) {
  const [first] = draft.breakouts;
  const reference = first == null ? null : findReference(draft, first);
  return reference == null
    ? null
    : getColumnName(reference.series.base, reference.column);
}

/**
 * PROTOTYPE ("Drop confirmation"): puts a grouping picked on one series on the chart's x-axis,
 * matched against every other series. It takes the place of the card's first grouping; a later
 * grouping by the same column goes away, as the card would be grouped by it twice.
 */
export function setXAxis(
  draft: CardDraft,
  reference: BuiltSeries,
  column: Lib.ColumnMetadata,
): CardDraft {
  const name = getColumnName(reference.base, column);
  const isPickedColumn = (breakout: BreakoutDraft) => {
    const used = breakout.columns[reference.id];
    return used != null && getColumnName(reference.base, used) === name;
  };
  const [, ...others] = draft.breakouts;
  const picked = addBreakout({ ...draft, breakouts: [] }, reference, column);
  return {
    ...draft,
    breakouts: [
      ...picked.breakouts,
      ...others.filter((breakout) => !isPickedColumn(breakout)),
    ],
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

// ── breaking a series out ──

// by name: the column of a grouping carries the card's time unit, and the series' own doesn't
const hasSameColumn = (
  base: SummaryBase,
  a: Lib.ColumnMetadata,
  b: Lib.ColumnMetadata,
) => getColumnName(base, a) === getColumnName(base, b);

/** The columns a series can be broken out by: its columns that it isn't grouped by already. */
export function getSplitColumns(draft: CardDraft, series: BuiltSeries) {
  const used = draft.breakouts.flatMap((breakout) => {
    const column = breakout.columns[series.id];
    return column == null ? [] : [column];
  });
  return getGroupingColumns(series.base).filter(
    (column) =>
      !used.some((usedColumn) =>
        hasSameColumn(series.base, usedColumn, column),
      ),
  );
}

/**
 * The series that can still be broken out. A chart splits a series by one column, so a series
 * that is broken out already isn't one of them.
 */
export function getSplittableSeries(draft: CardDraft) {
  return draft.series
    .filter(isBuiltSeries)
    .filter((series) => getSeriesSplits(draft.splits, series.id).length === 0);
}

/** Breaks one series out by one of its columns. The other series stay as they are. */
export function addSplit(
  draft: CardDraft,
  series: BuiltSeries,
  column: Lib.ColumnMetadata,
): CardDraft {
  return {
    ...draft,
    splits: [
      ...draft.splits,
      { id: createDraftId("split"), seriesId: series.id, column },
    ],
  };
}

export function removeSplit(draft: CardDraft, splitId: string): CardDraft {
  return {
    ...draft,
    splits: draft.splits.filter((split) => split.id !== splitId),
  };
}

export function setSplitColumn(
  draft: CardDraft,
  splitId: string,
  column: Lib.ColumnMetadata,
): CardDraft {
  return {
    ...draft,
    splits: draft.splits.map((split) =>
      split.id === splitId ? { ...split, column } : split,
    ),
  };
}
