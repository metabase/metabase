/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- the cljs module has no types */

import * as ML from "cljs/metabase.lib.js";
import { getDateFilterClause, getDatePickerValue } from "metabase/date-filters";
import * as Lib from "metabase-lib";
import type {
  DatabaseFeature,
  JsProductAnalysis,
  ProductAnalyticsKind,
} from "metabase-types/api";

import type {
  Analysis,
  AnalysisChanges,
  AnalysisDateRange,
  AnalysisDisplayInfo,
} from "./types";

const STAGE_INDEX = -1;

/**
 * What the cljs gives for `displayInfo`. Its date range is a filter clause,
 * which `getDatePickerValue` reads, so the cljs doesn't know the date picker's
 * types.
 */
type LibAnalysisDisplayInfo = {
  [K in ProductAnalyticsKind]: Omit<AnalysisDisplayInfo<K>, "date_range"> & {
    date_range: Lib.FilterClause;
  };
}[ProductAnalyticsKind];

/** What a database has to support to run a kind of analysis. */
export function requiredFeatures(
  kind: ProductAnalyticsKind,
): DatabaseFeature[] {
  return ML.analysis_required_features(kind);
}

/** A new analysis of an event table, with every default. */
export function fromTableMetadata(
  metadataProvider: Lib.MetadataProvider,
  tableMetadata: Lib.TableMetadata,
  kind: ProductAnalyticsKind,
): Analysis {
  return ML.analysis_from_table_metadata(metadataProvider, tableMetadata, kind);
}

export function fromJsAnalysis(
  metadataProvider: Lib.MetadataProvider,
  jsAnalysis: JsProductAnalysis,
): Analysis {
  return ML.analysis_from_js_analysis(metadataProvider, jsAnalysis);
}

export function toJsAnalysis(analysis: Analysis): JsProductAnalysis {
  return ML.analysis_to_js_analysis(analysis);
}

function libDisplayInfo(analysis: Analysis): LibAnalysisDisplayInfo {
  return ML.analysis_display_info(analysis);
}

export function displayInfo(analysis: Analysis): AnalysisDisplayInfo {
  const { date_range: dateRangeFilter, ...info } = libDisplayInfo(analysis);
  return { ...info, date_range: getDateRangeValue(analysis, dateRangeFilter) };
}

export function updateAnalysis(
  analysis: Analysis,
  { date_range: dateRange, ...changes }: AnalysisChanges,
): Analysis {
  return ML.analysis_update(
    analysis,
    dateRange === undefined
      ? changes
      : { ...changes, date_range: getDateRangeFilter(analysis, dateRange) },
  );
}

/** The query whose filters are the analysis's, for the filter pickers. */
export function filterQuery(analysis: Analysis): Lib.Query {
  return ML.analysis_filter_query(analysis);
}

/** The query the breakout picker picks a column from. */
export function breakoutQuery(analysis: Analysis): Lib.Query {
  return ML.analysis_breakout_query(analysis);
}

/** A query on the event table without filters, to build events on. */
export function eventQuery(analysis: Analysis): Lib.Query {
  return ML.analysis_event_query(analysis);
}

function getDateRangeValue(
  analysis: Analysis,
  dateRangeFilter: Lib.FilterClause,
): AnalysisDateRange {
  const value = getDatePickerValue(
    filterQuery(analysis),
    STAGE_INDEX,
    dateRangeFilter,
  );
  // Lib only accepts relative and specific dates, which the date picker reads.
  if (value === undefined || value.type === "exclude") {
    throw new Error("The date picker can't read the analysis's date range");
  }
  return value;
}

/**
 * `dateRange` as a filter on the column of the analysis's current date range,
 * which the planner moves to the Event time column. So the analysis takes a new
 * date range even when its query lacks the Event time column.
 */
function getDateRangeFilter(
  analysis: Analysis,
  dateRange: AnalysisDateRange,
): Lib.ExpressionClause {
  const query = filterQuery(analysis);
  const currentFilter = libDisplayInfo(analysis).date_range;
  const parts =
    Lib.relativeDateFilterParts(query, STAGE_INDEX, currentFilter) ??
    Lib.specificDateFilterParts(query, STAGE_INDEX, currentFilter);
  // Lib only accepts relative and specific dates.
  if (parts === null) {
    throw new Error(
      "The analysis's date range isn't relative or specific dates",
    );
  }
  return getDateFilterClause(parts.column, dateRange);
}

/**
 * The query that the analysis runs, or, with a drill, the query of the actors
 * in the drill's cell. Throws when it can't build one.
 */
export function buildQuery(analysis: Analysis): Lib.Query {
  return ML.analysis_compile_to_query(analysis);
}
