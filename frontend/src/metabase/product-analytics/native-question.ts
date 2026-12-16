import * as Lib from "metabase-lib";
import type { VisualizationSettings } from "metabase-types/api";

/** Whether the current user can see and edit `query` as a native query. */
export const canWriteNativeQuery = (query: Lib.Query): boolean =>
  Lib.databaseDisplayInfo(query)?.nativePermissions === "write";

/**
 * An analysis's chart settings, for an ordinary question. Its "Stack series"
 * draws a panel per group in one chart, in place of small multiples, which
 * only an analysis can turn off.
 */
export const getNativeQuestionVizSettings = ({
  "small_multiples.column": smallMultiplesColumn,
  ...vizSettings
}: VisualizationSettings): VisualizationSettings =>
  smallMultiplesColumn != null
    ? { ...vizSettings, "graph.split_panels": true }
    : vizSettings;
