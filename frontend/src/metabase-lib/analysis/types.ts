import type {
  RelativeDatePickerValue,
  SpecificDatePickerValue,
} from "metabase/date-filters";
import type {
  HabitAnalysisValues,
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
  /** The colors the user picked, by the key of the analysis's color slot. */
  "display.colors": Record<string, string>;
};

export type HabitAnalysisDisplayInfo = CommonAnalysisDisplayInfo & {
  kind: "habit";
  /** The event that counts as showing up. `null` when every event counts. */
  "habit.active": AnalysisEvent | null;
  "habit.values": HabitAnalysisValues;
};

type AnalysisDisplayInfoByKind = {
  habit: HabitAnalysisDisplayInfo;
};

/**
 * What an analysis holds. MBQL values, like the breakout and an event's
 * conditions, are Lib clauses, but the date range is a date picker value.
 * The filters aren't among them: `filterQuery` has them.
 */
export type AnalysisDisplayInfo<
  K extends ProductAnalyticsKind = ProductAnalyticsKind,
> = AnalysisDisplayInfoByKind[K];

/** New values for some of what an analysis holds. */
export type AnalysisChanges = Partial<Omit<AnalysisDisplayInfo, "kind">> & {
  /** Replaces every filter. */
  filters?: FilterClause[];
};
