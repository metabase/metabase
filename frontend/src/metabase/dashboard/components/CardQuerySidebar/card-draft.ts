/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import { t } from "ttag";

import {
  type SummarySession,
  getSummaryQuestion,
} from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import type {
  SummaryBase,
  SummaryDefinition,
  SummaryValue,
} from "metabase/query_builder/components/view/SummarySidebar/types";
import {
  addCountValue,
  addMetricValue,
  buildSummaryQuery,
  changeValueOperator,
  dropOnWell,
  getAvailableMetrics,
  getColumnOperatorOptions,
  getItemKey,
  getItemLabels,
  getMetricLabel,
} from "metabase/query_builder/components/view/SummarySidebar/utils";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Card, CardId } from "metabase-types/api";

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

export type CardDraft = {
  series: SeriesDraft[];
  breakouts: BreakoutDraft[];
};

export const EMPTY_DRAFT: CardDraft = { series: [], breakouts: [] };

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

/** Everything a series on this table can measure: a count, the table's metrics, its columns. */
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

/** The metric named `metricName`, as a value, when the table has it. */
export function findMetricValue(base: SummaryBase, metricName: string) {
  const metric = getAvailableMetrics(base, "").find(
    (metric) => getMetricLabel(base, metric) === metricName,
  );
  return metric == null
    ? null
    : getFirstValue(addMetricValue(base, EMPTY_DEFINITION, metric));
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
  return Lib.sourceTableOrCardId(series.base.query);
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
  return getSummaryQuestion(session);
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

/** A grouping's name: the column of the first series that has one, with its unit ("…: Month"). */
export function getBreakoutLabel(draft: CardDraft, breakout: BreakoutDraft) {
  for (const series of draft.series.filter(isBuiltSeries)) {
    const column = breakout.columns[series.id];
    if (column != null) {
      const definition = dropOnWell(
        series.base,
        EMPTY_DEFINITION,
        { kind: "column", column, label: "" },
        "columns",
      );
      const dimension = definition.columns[0];
      const labels = getItemLabels(
        series.base,
        definition,
        buildSummaryQuery(series.base, definition),
      );
      return (
        (dimension && labels.get(dimension.id)) ??
        getColumnName(series.base, column)
      );
    }
  }
  return t`Grouping`;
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
