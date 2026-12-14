import * as ML from "cljs/metabase.lib.js";
import type { ProductAnalysis, RowValue } from "metabase-types/api";

import type {
  BreakoutClause,
  ColumnUniqueKey,
  FilterClause,
  Query,
} from "./query/types";

/**
 * What the product analytics planner builds an analysis's query from: a saved
 * analysis, with its base query and event as `Lib` values, and an optional
 * drill, which isn't saved. The date range is a filter in the base query.
 * Habit only counts people, so the planner doesn't read `counting` yet. The
 * display settings change the chart, not the query.
 */
export type AnalysisState = Omit<
  ProductAnalysis,
  | "base_query"
  | "date_range"
  | "counting"
  | "display.settings"
  | "display.colors"
  | "habit.active"
  | "breakout"
> & {
  /** A query on the event table, with the analysis's filters and date range. */
  base_query: Query;
  breakout: BreakoutClause | null;
  drill: AnalysisDrill | null;
  "habit.active": AnalysisEvent | null;
};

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
