import type { ComponentType } from "react";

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

/** An analysis's settings, for a kind of analysis. */
export type AnalysisInfo<K extends ProductAnalyticsKind> = Extract<
  LibAnalysis.AnalysisDisplayInfo,
  { kind: K }
>;

/** The values a kind of analysis offers for each common setting. */
export type CommonSettingsOptions = {
  counting: readonly ProductAnalysisCounting[];
  granularity: readonly ProductAnalysisGranularity[];
};

/** The props of the settings a kind of analysis shows in the setup panel. */
export type SetupSettingsProps<K extends ProductAnalyticsKind> = {
  info: AnalysisInfo<K>;
  /** The event table's query, to build events on. */
  eventQuery: Lib.Query;
  onChange: (changes: LibAnalysis.AnalysisChanges) => void;
};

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
  SetupSettings: ComponentType<SetupSettingsProps<K>>;
  getTitle: (info: AnalysisInfo<K>) => string;
  getDisplay: (info: AnalysisInfo<K>) => CardDisplayType;
  /** The chart settings the analysis derives, with the picked colors. */
  getVizSettings: (info: AnalysisInfo<K>) => VisualizationSettings;
  /** The colors the user can pick, in the order the display panel lists them. */
  getColorSlots: (info: AnalysisInfo<K>) => ColorSlot[];
  /**
   * How a drill's result is shown, like titles for the analysis's own columns
   * in it. `breakoutQuery` is the analysis's.
   */
  getDrillVizSettings: (
    info: AnalysisInfo<K>,
    breakoutQuery: Lib.Query,
  ) => VisualizationSettings;
  /**
   * A title for what a drill shows, e.g. "People active on 6 days", from the
   * drill's values by column name. Null when it can't say.
   */
  describeDrill: (
    info: AnalysisInfo<K>,
    values: ReadonlyMap<string, DrillValue>,
  ) => string | null;
};
