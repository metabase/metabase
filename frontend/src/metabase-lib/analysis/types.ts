import type {
  RelativeDatePickerValue,
  SpecificDatePickerValue,
} from "metabase/date-filters";
import type {
  CohortsLines,
  CohortsReturnRule,
  CohortsValues,
  CohortsView,
  CohortsXAxis,
  HabitAnalysisValues,
  LifecycleState,
  ProductAnalysisColorName,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  ProductAnalyticsKind,
  RowValue,
  VisualizationSettings,
} from "metabase-types/api";

import type {
  BreakoutClause,
  ColumnUniqueKey,
  FilterClause,
} from "../query/types";

declare const AnalysisSymbol: unique symbol;

export type Analysis = unknown & { _opaque: typeof AnalysisSymbol };

/** An event: rows of the event table that match all of its conditions. */
export type AnalysisEvent = {
  /** `null` while the name is generated from the conditions. */
  name: string | null;
  conditions: FilterClause[];
};

/** A clicked cell of an analysis's chart, to show the actors in it. */
export type AnalysisDrill = {
  type: "actors";
  dimensions: AnalysisDrillDimension[];
};

/** A clicked cell's value in one of the chart query's result columns. */
export type AnalysisDrillDimension = {
  column: ColumnUniqueKey;
  value: RowValue;
};

/** A date picker value for one span of time: relative or specific dates. */
export type AnalysisDateRange =
  | RelativeDatePickerValue
  | SpecificDatePickerValue;

type CommonAnalysisDisplayInfo = {
  /** The events the analysis looks at, by the time in their Event time column. */
  date_range: AnalysisDateRange;
  counting: ProductAnalysisCounting;
  granularity: ProductAnalysisGranularity;
  "columns.person": ColumnUniqueKey;
  "columns.timestamp": ColumnUniqueKey;
  breakout: BreakoutClause | null;
  drill: AnalysisDrill | null;
  /**
   * The chart settings the user changed. The ones the analysis derives
   * itself aren't among them.
   */
  "display.settings": VisualizationSettings;
  /**
   * The names of the palette colors the user picked, by the key of the
   * analysis's color slot.
   */
  "display.colors": Partial<Record<string, ProductAnalysisColorName>>;
};

export type HabitAnalysisDisplayInfo = CommonAnalysisDisplayInfo & {
  kind: "habit";
  /** The event that counts as showing up. `null` when every event counts. */
  "habit.active": AnalysisEvent | null;
  "habit.values": HabitAnalysisValues;
};

export type LifecycleAnalysisDisplayInfo = CommonAnalysisDisplayInfo & {
  kind: "lifecycle";
  /** `null` when the event table had no session column. */
  "columns.session": ColumnUniqueKey | null;
  /** The event that counts as being active. `null` when every event counts. */
  "lifecycle.active": AnalysisEvent | null;
  /** The states the chart shows. Empty when the user unchecked every one. */
  "lifecycle.shown": LifecycleState[];
};

export type CohortsAnalysisDisplayInfo = CommonAnalysisDisplayInfo & {
  kind: "cohorts";
  /** The event that puts a person in a cohort. `null` when any event does. */
  "cohorts.start": AnalysisEvent | null;
  /** The event that counts as coming back. `null` when any event does. */
  "cohorts.return": AnalysisEvent | null;
  "cohorts.return_rule": CohortsReturnRule;
  "cohorts.show_empty_periods": boolean;
  "cohorts.view": CohortsView;
  /** `null` when the analysis has no lines to pick, like the table. */
  "cohorts.lines": CohortsLines | null;
  /** `null` when the analysis has no x-axis to pick, like the average. */
  "cohorts.x_axis": CohortsXAxis | null;
  "cohorts.values": CohortsValues;
};

type AnalysisDisplayInfoByKind = {
  habit: HabitAnalysisDisplayInfo;
  lifecycle: LifecycleAnalysisDisplayInfo;
  cohorts: CohortsAnalysisDisplayInfo;
};

/**
 * What an analysis holds. MBQL values, like the breakout and an event's
 * conditions, are Lib clauses, but the date range is a date picker value.
 * The filters aren't among them: `filterQuery` has them.
 */
export type AnalysisDisplayInfo<
  K extends ProductAnalyticsKind = ProductAnalyticsKind,
> = AnalysisDisplayInfoByKind[K];

/** Settings that are `null` only while they don't apply, which isn't a value to set. */
type ConditionalSetting = "cohorts.lines" | "cohorts.x_axis";

type SettingValues<Info> = {
  [S in keyof Info]: S extends ConditionalSetting
    ? NonNullable<Info[S]>
    : Info[S];
};

type AnalysisChangesByKind = {
  [K in ProductAnalyticsKind]: Partial<
    SettingValues<Omit<AnalysisDisplayInfo<K>, "kind">>
  > & {
    /** Replaces every filter. */
    filters?: FilterClause[];
  };
};

/**
 * New values for some of what an analysis holds. Lib throws on a value that the
 * analysis's kind doesn't have.
 */
export type AnalysisChanges<
  K extends ProductAnalyticsKind = ProductAnalyticsKind,
> = AnalysisChangesByKind[K];
