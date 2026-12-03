import type { CompleteSettingDefinitions } from "metabase/viz-core";
import type * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  HabitAnalysis,
  ProductAnalysis,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  ProductAnalyticsKind,
  Table,
  VisualizationSettings,
} from "metabase-types/api";

/** The facts analysis settings are computed from. Choices belong in settings. */
export type AnalysisContext = {
  /** The event table, with its event settings. */
  table: Table;
  metadataProvider: Lib.MetadataProvider;
};

/**
 * The settings every kind of analysis has: what it stores, without its kind
 * and role columns, and a drill, which isn't saved.
 */
export type CommonSettings = Pick<
  ProductAnalysis,
  "base_query" | "date_range" | "counting" | "granularity"
> & {
  /** A clicked cell whose actors show in a modal. */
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
