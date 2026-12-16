/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- the cljs module has no types */
import { t } from "ttag";

import * as ML from "cljs/metabase.lib.js";
import { getDateFilterClause } from "metabase/date-filters";
import * as Lib from "metabase-lib";
import type {
  JsProductAnalysis,
  ProductAnalyticsKind,
} from "metabase-types/api";

import { parseDateRange } from "./date-range";
import type { Analysis, AnalysisChanges, AnalysisDisplayInfo } from "./types";

const STAGE_INDEX = -1;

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

export function displayInfo(analysis: Analysis): AnalysisDisplayInfo {
  return ML.analysis_display_info(analysis);
}

export function updateAnalysis(
  analysis: Analysis,
  changes: AnalysisChanges,
): Analysis {
  return ML.analysis_update(analysis, changes);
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

function getDateRangeFilter(
  query: Lib.Query,
  timestampColumnKey: Lib.ColumnUniqueKey,
  dateRange: string,
): Lib.ExpressionClause {
  const timestampColumn = Lib.returnedColumns(query, STAGE_INDEX).find(
    (column) => Lib.columnUniqueKey(column) === timestampColumnKey,
  );
  if (timestampColumn === undefined) {
    throw new Error(t`Couldn't find the Event time column`);
  }
  const value = parseDateRange(dateRange);
  if (value === undefined) {
    throw new Error(`Invalid date range ${dateRange}`);
  }
  return getDateFilterClause(timestampColumn, value);
}

/**
 * The query that the analysis runs, or, with a drill, the query of the actors
 * in the drill's cell. Throws when it can't build one.
 */
export function buildQuery(analysis: Analysis): Lib.Query {
  const info = displayInfo(analysis);
  const query = filterQuery(analysis);
  // A stopgap: this belongs in Lib's planner, but the backend's date range
  // parser doesn't run in cljs. Here the date picker's parser makes the filter,
  // and when a card is saved, the backend adds its own.
  const dateFilteredQuery = Lib.filter(
    query,
    STAGE_INDEX,
    getDateRangeFilter(query, info["columns.timestamp"], info.date_range),
  );
  return ML.analysis_compile_to_query(
    updateAnalysis(analysis, {
      filters: Lib.filters(dateFilteredQuery, STAGE_INDEX),
    }),
  );
}
