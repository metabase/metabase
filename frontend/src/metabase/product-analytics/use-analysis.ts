import { useMemo } from "react";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useMetadataProvider } from "metabase/metadata-store";
import * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  ProductAnalyticsKind,
  RawSeries,
  Table,
  VisualizationSettings,
} from "metabase-types/api";

import { computeAnalysisSettings, getAnalysisConfig } from "./analyses/config";
import type { AnalysisSettingsByKind } from "./analyses/types";
import { getAnalysisState } from "./analysis-state";
import { useStableQuery } from "./use-stable-value";

export type DrillBuild =
  | { query: Lib.Query; error?: never }
  | { query?: never; error: unknown };

type AnalysisBuild<K extends ProductAnalyticsKind> =
  | {
      settings: AnalysisSettingsByKind[K];
      baseQuery: Lib.Query;
      title: string;
      display: CardDisplayType;
      vizSettings: VisualizationSettings;
      query: Lib.Query;
      drill: DrillBuild | undefined;
      error?: never;
    }
  | {
      /** Missing when the settings can't be computed. */
      settings?: AnalysisSettingsByKind[K];
      baseQuery?: Lib.Query;
      title?: never;
      display?: never;
      vizSettings?: never;
      query?: never;
      drill?: never;
      error: unknown;
    };

function buildDrill(analysisState: Lib.AnalysisState): DrillBuild | undefined {
  if (analysisState.drill === null) {
    return undefined;
  }
  try {
    return { query: Lib.buildProductAnalyticsQuery(analysisState) };
  } catch (error) {
    return { error };
  }
}

function buildAnalysis<K extends ProductAnalyticsKind>(
  kind: K,
  table: Table,
  storedSettings: Record<string, unknown>,
  metadataProvider: Lib.MetadataProvider,
): AnalysisBuild<K> {
  let settings: AnalysisSettingsByKind[K];
  let baseQuery: Lib.Query;
  try {
    settings = computeAnalysisSettings(
      kind,
      { table, metadataProvider },
      storedSettings,
    );
    baseQuery = Lib.fromJsQuery(metadataProvider, settings.base_query);
  } catch (error) {
    return { error };
  }
  try {
    const config = getAnalysisConfig(kind);
    const analysisState = getAnalysisState({
      kind,
      settings,
      table,
      baseQuery,
    });
    return {
      settings,
      baseQuery,
      title: config.getTitle(settings),
      display: config.getDisplay(settings),
      vizSettings: config.getVizSettings(settings),
      query: Lib.buildProductAnalyticsQuery({ ...analysisState, drill: null }),
      drill: buildDrill(analysisState),
    };
  } catch (error) {
    return { settings, baseQuery, error };
  }
}

type UseAnalysisOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  /** An event table that's set up for product analysis, once it's loaded. */
  table: Table | undefined;
  /** The settings the user changed. Invalid values fall back to defaults. */
  storedSettings: Record<string, unknown>;
};

type UseAnalysisResult<K extends ProductAnalyticsKind> = {
  /** Undefined without a table, and when they can't be computed. */
  settings: AnalysisSettingsByKind[K] | undefined;
  /** The `base_query` setting as a query. Undefined along with `settings`. */
  baseQuery: Lib.Query | undefined;
  /** The title, display and viz settings are undefined along with `query`. */
  title: string | undefined;
  display: CardDisplayType | undefined;
  vizSettings: VisualizationSettings | undefined;
  /**
   * The query that runs. Undefined without a table, and when it can't be
   * built. It keeps its identity while it's unchanged.
   */
  query: Lib.Query | undefined;
  /** The `drill` setting's query. Undefined without a drill. */
  drill: DrillBuild | undefined;
  rawSeries: RawSeries | null;
  isRunning: boolean;
  /** Why the query couldn't be built, or why its run failed. */
  error: string | undefined;
};

/** Computes the analysis's settings, builds its query, and runs it. */
export const useAnalysis = <K extends ProductAnalyticsKind>({
  kind,
  table,
  storedSettings,
}: UseAnalysisOptions<K>): UseAnalysisResult<K> => {
  const metadataProvider = useMetadataProvider(table?.db_id ?? null);
  const build = useMemo(
    () =>
      table !== undefined
        ? buildAnalysis(kind, table, storedSettings, metadataProvider)
        : undefined,
    [kind, table, storedSettings, metadataProvider],
  );
  const query = useStableQuery(build?.query);
  const drillQuery = useStableQuery(build?.drill?.query);
  const datasetQuery = useMemo(
    () => (query !== undefined ? Lib.toJsQuery(query) : undefined),
    [query],
  );
  // `currentData`, not `data`: `data` keeps the previous query's result.
  const {
    currentData: dataset,
    error: requestError,
    isFetching,
  } = useGetAdhocQueryQuery(datasetQuery ?? skipToken);

  const rawSeries = useMemo(
    (): RawSeries | null =>
      build?.query !== undefined &&
      datasetQuery !== undefined &&
      dataset?.data !== undefined &&
      dataset.error === undefined
        ? [
            {
              card: {
                name: build.title,
                display: build.display,
                visualization_settings: build.vizSettings,
                dataset_query: datasetQuery,
              },
              data: dataset.data,
            },
          ]
        : null,
    [build, datasetQuery, dataset],
  );

  // A query that fails still answers 202, with its error in the body.
  const error = build?.error ?? requestError ?? dataset?.error;
  return {
    settings: build?.settings,
    baseQuery: build?.baseQuery,
    title: build?.title,
    display: build?.display,
    vizSettings: build?.vizSettings,
    query,
    drill: drillQuery !== undefined ? { query: drillQuery } : build?.drill,
    rawSeries,
    isRunning: isFetching,
    error: error !== undefined ? getErrorMessage(error) : undefined,
  };
};
