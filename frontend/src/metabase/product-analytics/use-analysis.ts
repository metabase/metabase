import { useMemo } from "react";

import { getErrorMessage } from "metabase/api/utils";
import { useMetadataProvider } from "metabase/metadata-store";
import * as Lib from "metabase-lib";
import type {
  Card,
  CardDisplayType,
  CardId,
  Dataset,
  DatasetQuery,
  ProductAnalysis,
  ProductAnalyticsKind,
  RawSeries,
  Table,
  VisualizationSettings,
} from "metabase-types/api";

import { computeAnalysisSettings, getAnalysisConfig } from "./analyses/config";
import type { AnalysisSettingsByKind, ColorSlot } from "./analyses/types";
import { getProductAnalysis } from "./analysis-card";
import { getAnalysisState } from "./analysis-state";
import {
  type AnalysisChartSettings,
  applyDisplaySettings,
} from "./display-settings";
import { useAnalysisRun } from "./use-analysis-run";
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
      analysisVizSettings: AnalysisChartSettings;
      vizSettings: VisualizationSettings;
      colorSlots: ColorSlot[];
      productAnalysis: ProductAnalysis;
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
      analysisVizSettings?: never;
      vizSettings?: never;
      colorSlots?: never;
      productAnalysis?: never;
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

type BuildAnalysisOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  table: Table;
  storedSettings: Record<string, unknown>;
  metadataProvider: Lib.MetadataProvider;
};

function buildAnalysis<K extends ProductAnalyticsKind>({
  kind,
  table,
  storedSettings,
  metadataProvider,
}: BuildAnalysisOptions<K>): AnalysisBuild<K> {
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
      baseQuery,
    });
    const analysisVizSettings: AnalysisChartSettings = {
      defaultSettings: config.getDefaultDisplaySettings(settings),
      derivedSettings: config.getVizSettings(settings),
    };
    return {
      settings,
      baseQuery,
      title: config.getTitle(settings),
      display: config.getDisplay(settings),
      analysisVizSettings,
      vizSettings: applyDisplaySettings(
        analysisVizSettings,
        settings["display.settings"],
      ),
      colorSlots: config.getColorSlots(settings),
      productAnalysis: getProductAnalysis({ kind, settings }),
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
  /**
   * The saved card to run instead of the built query, while the analysis is
   * the saved one.
   */
  cardId?: CardId;
  /**
   * The saved card of a viewer who can't load the table. With no table to
   * build the analysis from, its result is drawn with the card's own display
   * and viz settings.
   */
  viewOnlyCard?: Card;
};

type UseAnalysisResult<K extends ProductAnalyticsKind> = {
  /** Undefined without a table, and when they can't be computed. */
  settings: AnalysisSettingsByKind[K] | undefined;
  /** The `base_query` setting as a query. Undefined along with `settings`. */
  baseQuery: Lib.Query | undefined;
  /** The title, display, viz settings and color slots are undefined along with `query`. */
  title: string | undefined;
  display: CardDisplayType | undefined;
  /** The chart settings the analysis gives, before the user's changes. */
  analysisVizSettings: AnalysisChartSettings | undefined;
  /** The analysis's chart settings, with the user's display settings. */
  vizSettings: VisualizationSettings | undefined;
  colorSlots: ColorSlot[] | undefined;
  /** The analysis to save. Undefined along with the query. */
  productAnalysis: ProductAnalysis | undefined;
  /**
   * The query that runs. Undefined without a table, and when it can't be
   * built. It keeps its identity while it's unchanged.
   */
  query: Lib.Query | undefined;
  /** `query` as JSON. Undefined along with it. */
  datasetQuery: DatasetQuery | undefined;
  /** The `drill` setting's query. Undefined without a drill. */
  drill: DrillBuild | undefined;
  rawSeries: RawSeries | null;
  dataset: Dataset | undefined;
  isRunning: boolean;
  /** Why the query couldn't be built, or why its run failed. */
  error: string | undefined;
};

/**
 * Computes the analysis's settings, builds its query, and runs it, or runs
 * `cardId` when it's given. It doesn't run again when the card is renamed, or
 * when the query it ran is saved as the card.
 */
export const useAnalysis = <K extends ProductAnalyticsKind>({
  kind,
  table,
  storedSettings,
  cardId,
  viewOnlyCard,
}: UseAnalysisOptions<K>): UseAnalysisResult<K> => {
  const metadataProvider = useMetadataProvider(table?.db_id ?? null);
  const build = useMemo(
    () =>
      table !== undefined
        ? buildAnalysis({
            kind,
            table,
            storedSettings,
            metadataProvider,
          })
        : undefined,
    [kind, table, storedSettings, metadataProvider],
  );
  const query = useStableQuery(build?.query);
  const drillQuery = useStableQuery(build?.drill?.query);
  const datasetQuery = useMemo(
    () => (query !== undefined ? Lib.toJsQuery(query) : undefined),
    [query],
  );
  const {
    dataset,
    error: requestError,
    isRunning,
  } = useAnalysisRun({ cardId, datasetQuery });

  const rawSeries = useMemo((): RawSeries | null => {
    if (dataset?.data === undefined || dataset.error !== undefined) {
      return null;
    }
    if (build?.query !== undefined && datasetQuery !== undefined) {
      return [
        {
          card: {
            id: cardId,
            type: "product-analysis",
            name: build.title,
            display: build.display,
            visualization_settings: build.vizSettings,
            dataset_query: datasetQuery,
          },
          data: dataset.data,
        },
      ];
    }
    return viewOnlyCard !== undefined
      ? [{ card: viewOnlyCard, data: dataset.data }]
      : null;
  }, [build, datasetQuery, dataset, cardId, viewOnlyCard]);

  // A query that fails still answers 202, with its error in the body.
  const error = build?.error ?? requestError ?? dataset?.error;
  return {
    settings: build?.settings,
    baseQuery: build?.baseQuery,
    title: build?.title,
    display: build?.display,
    analysisVizSettings: build?.analysisVizSettings,
    vizSettings: build?.vizSettings,
    colorSlots: build?.colorSlots,
    productAnalysis: build?.productAnalysis,
    query,
    datasetQuery,
    drill: drillQuery !== undefined ? { query: drillQuery } : build?.drill,
    rawSeries,
    dataset: rawSeries !== null ? dataset : undefined,
    isRunning,
    error: error !== undefined ? getErrorMessage(error) : undefined,
  };
};
