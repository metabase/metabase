import type { VisualizationSettings } from "./card";
import type {
  ColumnUniqueKey,
  DatasetQuery,
  JsBreakoutClause,
  JsFilterClause,
} from "./query";

export const PRODUCT_ANALYTICS_KINDS = ["habit"] as const;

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

/**
 * A saved analysis, as a card's `product_analysis`: its kind, every one of its
 * settings, and the event table's role columns when it was saved. Each kind
 * has its own type, told apart by `kind`.
 */
export type ProductAnalysis = HabitAnalysis;
