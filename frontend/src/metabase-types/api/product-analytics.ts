export const PRODUCT_ANALYTICS_KINDS = ["habit", "cohorts"] as const;

export type ProductAnalyticsKind = (typeof PRODUCT_ANALYTICS_KINDS)[number];

declare const JsProductAnalysisSymbol: unique symbol;
/**
 * A product analysis as JSON, from `LibAnalysis.toJsAnalysis`, as in a card's
 * `product_analysis`. Only its kind can be read without Lib.
 */
export type JsProductAnalysis = unknown & {
  kind: ProductAnalyticsKind;
  _opaque: typeof JsProductAnalysisSymbol;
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

export type CohortsView = "table" | "curves";

/** A retention curve per cohort, or one pooled over the people of all cohorts. */
export type CohortsLines = "each" | "average";

export type CohortsXAxis = "since-start" | "date";

export type CohortsValues = "percent" | "count";
