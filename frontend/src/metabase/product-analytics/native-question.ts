import { hasOneSeriesPerSmallMultiple } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type { VisualizationSettings } from "metabase-types/api";

/** Whether the current user can see and edit `query` as a native query. */
export const canWriteNativeQuery = (query: Lib.Query): boolean =>
  Lib.databaseDisplayInfo(query)?.nativePermissions === "write";

/**
 * An analysis's chart settings, for an ordinary question. Its "Stack series"
 * draws a panel per series in one chart, in place of small multiples, which
 * only an analysis can turn off. When the small multiples' groups aren't the
 * series, a question can't draw them apart.
 */
export const getNativeQuestionVizSettings = (
  settings: VisualizationSettings,
): VisualizationSettings => {
  const { "small_multiples.column": _smallMultiplesColumn, ...vizSettings } =
    settings;
  return hasOneSeriesPerSmallMultiple(settings)
    ? { ...vizSettings, "graph.split_panels": true }
    : vizSettings;
};
