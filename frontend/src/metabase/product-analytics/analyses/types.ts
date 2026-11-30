import type { CompleteSettingDefinitions } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  DatasetQuery,
  DateTimeAbsoluteUnit,
  ProductAnalyticsKind,
  Table,
  VisualizationSettings,
} from "metabase-types/api";

import type { JsEventDefinition } from "../event-definition";

/** What an analysis counts. */
export type Grain = "person" | "session" | "event";

/** The time unit an analysis buckets events by. */
export type Granularity = Extract<
  DateTimeAbsoluteUnit,
  "day" | "week" | "month"
>;

/** The facts analysis settings are computed from. Choices belong in settings. */
export type AnalysisContext = {
  /** The event table, with its event settings. */
  table: Table;
  metadataProvider: Lib.MetadataProvider;
};

export type CommonSettings = {
  /**
   * A one-stage query on the event table that holds the analysis's filters.
   * The date range isn't in it.
   */
  base_query: DatasetQuery;
  /** A date filter in the format dashboard date filters use, e.g. "past90days". */
  date_range: string;
  counting: Grain;
  granularity: Granularity;
  drill: Lib.AnalysisDrill | null;
};

/** What a kind of analysis can count and bucket by. The first of each is the default. */
export type CommonSettingsOptions = {
  grains: readonly [Grain, ...Grain[]];
  granularities: readonly [Granularity, ...Granularity[]];
};

/** How Habit shows how many people showed up in each number of periods. */
export type HabitValues = "count" | "percent";

export type HabitSettings = CommonSettings & {
  /** The event that counts as showing up. `null` when every event counts. */
  "habit.active": JsEventDefinition | null;
  "habit.values": HabitValues;
};

export type AnalysisSettingsByKind = {
  habit: HabitSettings;
};

export type AnalysisSettingDefinitions<TSettings> = CompleteSettingDefinitions<
  AnalysisContext,
  TSettings
>;

export type AnalysisConfig<K extends ProductAnalyticsKind> = {
  options: CommonSettingsOptions;
  settings: AnalysisSettingDefinitions<AnalysisSettingsByKind[K]>;
  getTitle: (settings: AnalysisSettingsByKind[K]) => string;
  getDisplay: (settings: AnalysisSettingsByKind[K]) => CardDisplayType;
  getVizSettings: (
    settings: AnalysisSettingsByKind[K],
  ) => VisualizationSettings;
  /** Whether the analysis can describe a drill. */
  isDrillValid: (drill: Lib.AnalysisDrill) => boolean;
  /**
   * What a valid drill's actors have in common, e.g. "People active on 6 days".
   * Throws for a drill that isn't valid.
   */
  describeDrill: (
    settings: AnalysisSettingsByKind[K],
    drill: Lib.AnalysisDrill,
  ) => string;
};
