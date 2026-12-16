import type { VisualizationSettings } from "./card";
import type {
  ColumnUniqueKey,
  DatasetQuery,
  JsBreakoutClause,
  JsFilterClause,
} from "./query";

export const PRODUCT_ANALYTICS_KINDS = ["habit", "cohorts"] as const;

export type ProductAnalyticsKind = (typeof PRODUCT_ANALYTICS_KINDS)[number];

/** An event: a filter on the event table. */
export type ProductAnalysisEvent = {
  /** `null` while the name is generated from the conditions. */
  name: string | null;
  /** An event matches when every condition does. There's at least one. */
  conditions: JsFilterClause[];
};

/** What an analysis counts. */
export type ProductAnalysisCounting = "person" | "session" | "event";

/** The time unit an analysis buckets events by. */
export type ProductAnalysisGranularity = "day" | "week" | "month";

/** Whether Habit shows a count of people or a percentage. */
export type HabitAnalysisValues = "count" | "percent";

/**
 * When a person counts as back in a period: when they did the return event in
 * that period, or in that period or any later one.
 */
export type CohortsReturnRule = "exactly" | "or-later";

/** What every kind of analysis stores. */
export type CommonProductAnalysis = {
  /**
   * A one-stage query on the event table that holds the analysis's filters.
   * The date range isn't in it.
   */
  base_query: DatasetQuery;
  /** A date filter in the format dashboard date filters use, e.g. "past90days". */
  date_range: string;
  counting: ProductAnalysisCounting;
  granularity: ProductAnalysisGranularity;
  "columns.person": ColumnUniqueKey;
  "columns.timestamp": ColumnUniqueKey;
  breakout: JsBreakoutClause | null;
  /**
   * The chart settings the user changed. The ones the analysis derives from
   * its other settings aren't among them.
   */
  "display.settings": VisualizationSettings;
  /** The colors the user picked, by the key of the analysis's color slot. */
  "display.colors": Record<string, string>;
};

export type HabitAnalysis = CommonProductAnalysis & {
  kind: "habit";
  /** The event that counts as showing up. `null` when every event counts. */
  "habit.active": ProductAnalysisEvent | null;
  "habit.values": HabitAnalysisValues;
};

export type CohortsAnalysis = CommonProductAnalysis & {
  kind: "cohorts";
  /** The event that puts a person in a cohort. `null` when any event does. */
  "cohorts.start": ProductAnalysisEvent | null;
  /** The event that counts as coming back. `null` when any event does. */
  "cohorts.return": ProductAnalysisEvent | null;
  "cohorts.return_rule": CohortsReturnRule;
  /**
   * Whether the table goes on after the last period that has any event, up
   * to the end of the date range. An analysis saved before this setting
   * existed doesn't have it.
   */
  "cohorts.show_empty_periods"?: boolean;
};

/**
 * A saved analysis, as a card's `product_analysis`: its kind, every one of its
 * settings, and the event table's role columns when it was saved. Each kind
 * has its own type, told apart by `kind`.
 */
export type ProductAnalysis = HabitAnalysis | CohortsAnalysis;
