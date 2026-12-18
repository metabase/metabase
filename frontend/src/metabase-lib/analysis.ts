import * as ML from "cljs/metabase.lib.js";
import type {
  CohortsAnalysis,
  CommonProductAnalysis,
  DatabaseFeature,
  HabitAnalysis,
  ProductAnalyticsKind,
  RowValue,
} from "metabase-types/api";

import type {
  BreakoutClause,
  ColumnUniqueKey,
  ExpressionClause,
  FilterClause,
  Query,
} from "./query/types";

export type CommonAnalysisState = Pick<
  CommonProductAnalysis,
  "columns.person" | "columns.timestamp" | "granularity"
> & {
  /** A query on the event table, with the analysis's filters. */
  base_query: Query;
  /**
   * A condition on the timestamp column. The planner adds it to the base
   * query, and reads the range's bounds from it.
   */
  date_range: ExpressionClause;
  drill: AnalysisDrill | null;
};

type HabitAnalysisState = CommonAnalysisState &
  Pick<HabitAnalysis, "kind" | "habit.values"> & {
    "habit.active": AnalysisEvent | null;
    breakout: BreakoutClause | null;
  };

type CohortsAnalysisState = CommonAnalysisState &
  Pick<CohortsAnalysis, "kind" | "cohorts.return_rule"> &
  Required<Pick<CohortsAnalysis, "cohorts.show_empty_periods">> & {
    "cohorts.start": AnalysisEvent | null;
    "cohorts.return": AnalysisEvent | null;
  };

export type AnalysisStateByKind = {
  habit: HabitAnalysisState;
  cohorts: CohortsAnalysisState;
};

/**
 * What the product analytics planner builds an analysis's query from: a saved
 * analysis, with its base query and events as `Lib` values, and an optional
 * drill, which isn't saved. The date range is a condition, not a string.
 * Every kind only counts people, so the planner doesn't read `counting` yet.
 * The display settings change the chart, not the query.
 */
export type AnalysisState = AnalysisStateByKind[ProductAnalyticsKind];

export type AnalysisDrill = {
  type: "actors";
  dimensions: AnalysisDrillDimension[];
};

export type AnalysisDrillDimension = {
  column: ColumnUniqueKey;
  value: RowValue;
};

/**
 * An event the planner reads. Other keys, like the event's name, are ignored.
 */
export type AnalysisEvent = {
  /**
   * Conditions on the base query's columns. An event matches when all of
   * them do. There's at least one.
   */
  conditions: FilterClause[];
};

export function buildProductAnalyticsQuery(
  analysisState: AnalysisState,
): Query {
  // eslint-disable-next-line @typescript-eslint/no-unsafe-call -- the cljs module has no types
  return ML.analysis_state_to_mbql(analysisState) as Query;
}

export function productAnalyticsRequiredFeatures(
  kind: ProductAnalyticsKind,
): DatabaseFeature[] {
  // eslint-disable-next-line @typescript-eslint/no-unsafe-call -- the cljs module has no types
  return ML.analysis_required_features(kind) as DatabaseFeature[];
}

export function productAnalyticsDateRangeHasBounds(
  query: Query,
  dateRange: ExpressionClause,
): boolean {
  // eslint-disable-next-line @typescript-eslint/no-unsafe-call -- the cljs module has no types
  return ML.analysis_date_range_has_bounds(query, dateRange) as boolean;
}
