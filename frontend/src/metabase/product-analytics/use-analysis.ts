import { useMemo } from "react";

import { getErrorMessage } from "metabase/api/utils";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type {
  Card,
  CardDisplayType,
  CardId,
  Dataset,
  DatasetQuery,
  RawSeries,
  VisualizationSettings,
} from "metabase-types/api";

import { getAnalysisConfig } from "./analyses/config";
import type { ColorSlot } from "./analyses/types";
import {
  type AnalysisChartSettings,
  applyDisplaySettings,
} from "./display-settings";
import { useAnalysisRun } from "./use-analysis-run";
import { useStableQuery } from "./use-stable-value";

export type DrillBuild =
  | { query: Lib.Query; error?: never }
  | { query?: never; error: unknown };

type AnalysisBuild =
  | {
      title: string;
      display: CardDisplayType;
      analysisVizSettings: AnalysisChartSettings;
      vizSettings: VisualizationSettings;
      colorSlots: ColorSlot[];
      query: Lib.Query;
      drill: DrillBuild | undefined;
      error?: never;
    }
  | {
      title?: never;
      display?: never;
      analysisVizSettings?: never;
      vizSettings?: never;
      colorSlots?: never;
      query?: never;
      drill?: never;
      error: unknown;
    };

function buildDrill(analysis: LibAnalysis.Analysis): DrillBuild {
  try {
    return { query: LibAnalysis.buildQuery(analysis) };
  } catch (error) {
    return { error };
  }
}

function buildAnalysis(
  analysis: LibAnalysis.Analysis,
  info: LibAnalysis.AnalysisDisplayInfo,
): AnalysisBuild {
  try {
    const config = getAnalysisConfig(info.kind);
    const analysisVizSettings: AnalysisChartSettings = {
      defaultSettings: config.getDefaultDisplaySettings(info),
      derivedSettings: config.getVizSettings(info),
    };
    return {
      title: config.getTitle(info),
      display: config.getDisplay(info),
      analysisVizSettings,
      vizSettings: applyDisplaySettings(
        analysisVizSettings,
        info["display.settings"],
      ),
      colorSlots: config.getColorSlots(info),
      query: LibAnalysis.buildQuery(
        LibAnalysis.updateAnalysis(analysis, { drill: null }),
      ),
      drill: info.drill !== null ? buildDrill(analysis) : undefined,
    };
  } catch (error) {
    return { error };
  }
}

type PickerQueries =
  | {
      filterQuery: Lib.Query;
      breakoutQuery: Lib.Query;
      eventQuery: Lib.Query;
      error?: never;
    }
  | {
      filterQuery?: never;
      breakoutQuery?: never;
      eventQuery?: never;
      error: unknown;
    };

// Apart from the analysis's own query, so that the pickers can still change an
// analysis whose query can't be built.
function getPickerQueries(analysis: LibAnalysis.Analysis): PickerQueries {
  try {
    return {
      filterQuery: LibAnalysis.filterQuery(analysis),
      breakoutQuery: LibAnalysis.breakoutQuery(analysis),
      eventQuery: LibAnalysis.eventQuery(analysis),
    };
  } catch (error) {
    return { error };
  }
}

type UseAnalysisOptions = {
  /** Undefined until it's known. */
  analysis: LibAnalysis.Analysis | undefined;
  /** The analysis's display info. Undefined along with `analysis`. */
  analysisInfo: LibAnalysis.AnalysisDisplayInfo | undefined;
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

type UseAnalysisResult = {
  /**
   * The query with the analysis's filters, for the filter pickers. The picker
   * queries are undefined without an analysis, and when they can't be read.
   */
  filterQuery: Lib.Query | undefined;
  /** The query the breakout picker picks a column from. */
  breakoutQuery: Lib.Query | undefined;
  /** The event table's query without filters, to build events on. */
  eventQuery: Lib.Query | undefined;
  /** The title, display, viz settings and color slots are undefined along with `query`. */
  title: string | undefined;
  display: CardDisplayType | undefined;
  /** The chart settings the analysis gives, before the user's changes. */
  analysisVizSettings: AnalysisChartSettings | undefined;
  /** The analysis's chart settings, with the user's display settings. */
  vizSettings: VisualizationSettings | undefined;
  colorSlots: ColorSlot[] | undefined;
  /**
   * The query that runs. Undefined without an analysis, and when it can't be
   * built. It keeps its identity while it's unchanged.
   */
  query: Lib.Query | undefined;
  /** `query` as JSON. Undefined along with it. */
  datasetQuery: DatasetQuery | undefined;
  /** The drill's query. Undefined without a drill. */
  drill: DrillBuild | undefined;
  rawSeries: RawSeries | null;
  dataset: Dataset | undefined;
  isRunning: boolean;
  /** Why a query couldn't be built, or why its run failed. */
  error: string | undefined;
  /**
   * What the user has to set up before there's a result to show. `null` when
   * the analysis is set up, and without one.
   */
  incompleteMessage: string | null;
};

/**
 * Builds the analysis's query and runs it, or runs `cardId` when it's given.
 * It doesn't run again when the card is renamed, or when the query it ran is
 * saved as the card.
 */
export const useAnalysis = ({
  analysis,
  analysisInfo,
  cardId,
  viewOnlyCard,
}: UseAnalysisOptions): UseAnalysisResult => {
  const build = useMemo(
    () =>
      analysis !== undefined && analysisInfo !== undefined
        ? buildAnalysis(analysis, analysisInfo)
        : undefined,
    [analysis, analysisInfo],
  );
  const pickerQueries = useMemo(
    () => (analysis !== undefined ? getPickerQueries(analysis) : undefined),
    [analysis],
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
  const error =
    build?.error ?? pickerQueries?.error ?? requestError ?? dataset?.error;
  return {
    filterQuery: pickerQueries?.filterQuery,
    breakoutQuery: pickerQueries?.breakoutQuery,
    eventQuery: pickerQueries?.eventQuery,
    title: build?.title,
    display: build?.display,
    analysisVizSettings: build?.analysisVizSettings,
    vizSettings: build?.vizSettings,
    colorSlots: build?.colorSlots,
    query,
    datasetQuery,
    drill: drillQuery !== undefined ? { query: drillQuery } : build?.drill,
    rawSeries,
    dataset: rawSeries !== null ? dataset : undefined,
    isRunning,
    error: error !== undefined ? getErrorMessage(error) : undefined,
    incompleteMessage:
      analysisInfo !== undefined
        ? getAnalysisConfig(analysisInfo.kind).getIncompleteMessage(
            analysisInfo,
          )
        : null,
  };
};
