import type { CompleteSettingDefinitions } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  CohortsAnalysis,
  CommonProductAnalysis,
  HabitAnalysis,
  JsBreakoutClause,
  ProductAnalysis,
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

/** What an analysis counts. */
export type ProductAnalysisCounting = "person" | "session" | "event";

/**
 * The settings every kind of analysis has on the page: what every kind
 * stores, and three that not every kind stores.
 */
export type CommonSettings = CommonProductAnalysis & {
  /** Not saved: every kind only counts people so far. */
  counting: ProductAnalysisCounting;
  /** Saved only by the kinds that offer a breakout. It's null for the rest. */
  breakout: JsBreakoutClause | null;
  /** A clicked cell, and what to show for it in a modal. It isn't saved. */
  drill: Lib.AnalysisDrill | null;
};

/** What a kind of analysis offers for each common setting. */
export type CommonSettingsOptions = {
  /** The first is the default. */
  counting: readonly [ProductAnalysisCounting, ...ProductAnalysisCounting[]];
  /** In the order the toolbar lists them. */
  granularity: readonly ProductAnalysisGranularity[];
  defaultGranularity: ProductAnalysisGranularity;
  breakout: boolean;
};

export type HabitSettings = CommonSettings &
  Pick<HabitAnalysis, "habit.active" | "habit.values">;

export type CohortsSettings = CommonSettings &
  Pick<
    CohortsAnalysis,
    "cohorts.start" | "cohorts.return" | "cohorts.return_rule"
  > &
  Required<Pick<CohortsAnalysis, "cohorts.show_empty_periods">>;

export type AnalysisSettingsByKind = {
  habit: HabitSettings;
  cohorts: CohortsSettings;
};

export type ProductAnalysisByKind = {
  [K in ProductAnalyticsKind]: Extract<ProductAnalysis, { kind: K }>;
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
  getPlannerState: (
    settings: AnalysisSettingsByKind[K],
    commonState: Lib.CommonAnalysisState,
  ) => Lib.AnalysisStateByKind[K];
  getProductAnalysis: (
    settings: AnalysisSettingsByKind[K],
    commonAnalysis: CommonProductAnalysis,
  ) => ProductAnalysisByKind[K];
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
