import type { ComponentType } from "react";

import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import type * as Lib from "metabase-lib";
import type * as LibAnalysis from "metabase-lib/analysis";
import type {
  CardDisplayType,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  ProductAnalyticsKind,
  VisualizationSettings,
} from "metabase-types/api";

import type { DrillValue } from "../drills/drill";

/** What a kind of analysis offers in the toolbar. */
export type ToolbarOptions = {
  counting: readonly ProductAnalysisCounting[];
  granularity: readonly ProductAnalysisGranularity[];
};

/** The props of what a kind of analysis shows in the setup panel. */
export type SetupSettingsProps<K extends ProductAnalyticsKind> = {
  info: LibAnalysis.AnalysisDisplayInfo<K>;
  /** The event table's query, to build events on. */
  eventQuery: Lib.Query;
  onChange: (changes: LibAnalysis.AnalysisChanges<K>) => void;
};

/** A color of the chart that the user can pick. */
export type ColorSlot = {
  /** Its key in the `display.colors` setting. */
  key: string;
  label: string;
  /** The picked palette color, or the chart's own. */
  colorName: MetabaseAccentColorKey;
};

/** The analysis's queries that the columns of a drill's result come from. */
export type DrillVizSettingsQueries = {
  breakoutQuery: Lib.Query;
  eventQuery: Lib.Query;
};

export type AnalysisConfig<K extends ProductAnalyticsKind> = {
  options: ToolbarOptions;
  SetupSettings: ComponentType<SetupSettingsProps<K>>;
  /** The settings that are changed less often, on a tab of their own. */
  AdvancedSettings?: ComponentType<SetupSettingsProps<K>>;
  /**
   * What the user has to do in the setup panel before the analysis has a
   * result to show. Null when it's set up.
   */
  getIncompleteMessage: (
    info: LibAnalysis.AnalysisDisplayInfo<K>,
  ) => string | null;
  getTitle: (info: LibAnalysis.AnalysisDisplayInfo<K>) => string;
  getDisplay: (info: LibAnalysis.AnalysisDisplayInfo<K>) => CardDisplayType;
  /** The chart settings the analysis derives, with the picked colors. */
  getVizSettings: (
    info: LibAnalysis.AnalysisDisplayInfo<K>,
  ) => VisualizationSettings;
  /** Display settings the analysis starts with, which the user can change. */
  getDefaultDisplaySettings: (
    info: LibAnalysis.AnalysisDisplayInfo<K>,
  ) => VisualizationSettings;
  /** The colors the user can pick, in the order the display panel lists them. */
  getColorSlots: (info: LibAnalysis.AnalysisDisplayInfo<K>) => ColorSlot[];
  /**
   * How a drill's result is shown, like titles for the analysis's own columns
   * in it.
   */
  getDrillVizSettings: (
    info: LibAnalysis.AnalysisDisplayInfo<K>,
    queries: DrillVizSettingsQueries,
  ) => VisualizationSettings;
  /**
   * A title for what a drill shows, e.g. "People active on 6 days", from the
   * drill's values by column name. Null when it can't say.
   */
  describeDrill: (
    info: LibAnalysis.AnalysisDisplayInfo<K>,
    values: ReadonlyMap<string, DrillValue>,
  ) => string | null;
};
