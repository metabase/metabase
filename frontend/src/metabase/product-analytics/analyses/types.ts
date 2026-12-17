import type { CompleteSettingDefinitions } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  CommonProductAnalysis,
  HabitAnalysis,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  ProductAnalyticsKind,
  Table,
  VisualizationSettings,
} from "metabase-types/api";

import type { DrillValue } from "../drills/drill";

/** The facts analysis settings are computed from. Choices belong in settings. */
export type AnalysisContext = {
  /** The event table, with its event settings. */
  table: Table;
  metadataProvider: Lib.MetadataProvider;
};

/**
 * The settings every kind of analysis has: what it stores, and a drill, which
 * isn't saved.
 */
export type CommonSettings = CommonProductAnalysis & {
  /** A clicked cell, and what to show for it in a modal. */
  drill: Lib.AnalysisDrill | null;
};

/**
 * The values a kind of analysis offers for each common setting. The first of
 * each is the default.
 */
export type CommonSettingsOptions = {
  counting: readonly [ProductAnalysisCounting, ...ProductAnalysisCounting[]];
  granularity: readonly [
    ProductAnalysisGranularity,
    ...ProductAnalysisGranularity[],
  ];
};

export type HabitSettings = CommonSettings &
  Pick<HabitAnalysis, "habit.active" | "habit.values">;

export type AnalysisSettingsByKind = {
  habit: HabitSettings;
};

export type AnalysisSettingDefinitions<TSettings> = CompleteSettingDefinitions<
  AnalysisContext,
  TSettings
>;

/** A color of the chart that the user can pick. */
export type ColorSlot = {
  /** Its key in the `display.colors` setting. */
  key: string;
  label: string;
  /** The picked color, or the chart's own. */
  color: string;
};

export type AnalysisConfig<K extends ProductAnalyticsKind> = {
  options: CommonSettingsOptions;
  settings: AnalysisSettingDefinitions<AnalysisSettingsByKind[K]>;
  getTitle: (settings: AnalysisSettingsByKind[K]) => string;
  getDisplay: (settings: AnalysisSettingsByKind[K]) => CardDisplayType;
  /** The chart settings the analysis derives, with the picked colors. */
  getVizSettings: (
    settings: AnalysisSettingsByKind[K],
  ) => VisualizationSettings;
  /** Display settings the analysis starts with, which the user can change. */
  getDefaultDisplaySettings: (
    settings: AnalysisSettingsByKind[K],
  ) => VisualizationSettings;
  /** The colors the user can pick, in the order the display panel lists them. */
  getColorSlots: (settings: AnalysisSettingsByKind[K]) => ColorSlot[];
  /**
   * How a drill's result is shown, like titles for the analysis's own columns
   * in it. `baseQuery` is the base query the settings were read from.
   */
  getDrillVizSettings: (
    settings: AnalysisSettingsByKind[K],
    baseQuery: Lib.Query,
  ) => VisualizationSettings;
  /**
   * A title for what a drill shows, e.g. "People active on 6 days", from the
   * drill's values by column name. Null when it can't say.
   */
  describeDrill: (
    settings: AnalysisSettingsByKind[K],
    values: ReadonlyMap<string, DrillValue>,
  ) => string | null;
};
