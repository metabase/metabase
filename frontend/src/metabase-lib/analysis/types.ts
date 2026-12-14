import type {
  HabitAnalysisValues,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  RowValue,
  VisualizationSettings,
} from "metabase-types/api";

import type {
  BreakoutClause,
  ColumnUniqueKey,
  FilterClause,
} from "../query/types";

declare const AnalysisSymbol: unique symbol;
/**
 * A product analysis. Read it with `displayInfo`, and change it with
 * `updateAnalysis`.
 */
export type Analysis = unknown & { _opaque: typeof AnalysisSymbol };

/** An event: rows of the event table that match all of its conditions. */
export type AnalysisEvent = {
  /** `null` while the name is generated from the conditions. */
  name: string | null;
  /** Conditions on the event table's columns. There's at least one. */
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

type CommonAnalysisDisplayInfo = {
  /** A date filter in the format dashboard date filters use, e.g. "past90days". */
  date_range: string;
  counting: ProductAnalysisCounting;
  granularity: ProductAnalysisGranularity;
  "columns.person": ColumnUniqueKey;
  "columns.timestamp": ColumnUniqueKey;
  breakout: BreakoutClause | null;
  /** Never saved. */
  drill: AnalysisDrill | null;
  /**
   * The chart settings the user changed. The ones the analysis derives from
   * its other settings aren't among them.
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

/**
 * Every setting of an analysis. The keys are the settings' keys as an analysis
 * stores them, like `date_range` and `"habit.active"`, not camelCase. MBQL
 * values, like the breakout and an event's conditions, are Lib clauses. The
 * filters aren't among them: `filterQuery` has them.
 */
export type AnalysisDisplayInfo = HabitAnalysisDisplayInfo;

/** New values for some of an analysis's settings. */
export type AnalysisChanges = Partial<Omit<AnalysisDisplayInfo, "kind">> & {
  /** Replaces every filter. */
  filters?: FilterClause[];
};
