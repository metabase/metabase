import * as ML from "cljs/metabase.lib.js";
import type {
  CohortsAnalysis,
  CommonProductAnalysis,
  HabitAnalysis,
  ProductAnalyticsKind,
  RowValue,
} from "metabase-types/api";

import type {
  BreakoutClause,
  ColumnUniqueKey,
  FilterClause,
  Query,
} from "./query/types";

/** What the planner reads of every kind of analysis. */
export type CommonAnalysisState = Pick<
  CommonProductAnalysis,
  "columns.person" | "columns.timestamp" | "granularity"
> & {
  /** A query on the event table, with the analysis's filters and date range. */
  base_query: Query;
  drill: AnalysisDrill | null;
};

export type HabitAnalysisState = CommonAnalysisState &
  Pick<HabitAnalysis, "kind" | "habit.values"> & {
    "habit.active": AnalysisEvent | null;
    breakout: BreakoutClause | null;
  };

export type CohortsAnalysisState = CommonAnalysisState &
  Pick<CohortsAnalysis, "kind" | "cohorts.return_rule"> & {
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
 * drill, which isn't saved. The date range is a filter in the base query.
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
