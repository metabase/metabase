import { t } from "ttag";

import * as ML from "cljs/metabase.lib.js";
import { getDateFilterClause } from "metabase/date-filters";
import * as Lib from "metabase-lib";
import type {
  DatasetQuery,
  EventTableSettings,
  HabitAnalysisValues,
  JsBreakoutClause,
  JsFilterClause,
  JsProductAnalysis,
  ProductAnalysisCounting,
  ProductAnalysisGranularity,
  ProductAnalyticsKind,
  VisualizationSettings,
} from "metabase-types/api";

import { parseDateRange } from "./date-range";
import type {
  Analysis,
  AnalysisChanges,
  AnalysisDisplayInfo,
  AnalysisDrill,
  AnalysisEvent,
} from "./types";

/*
 * A stub of the analysis API in TypeScript, to be replaced by Lib's. It
 * doesn't validate: an analysis holds whatever JSON it was given.
 */

const STAGE_INDEX = -1;

type JsAnalysisEvent = {
  name: string | null;
  conditions: JsFilterClause[];
};

/** What `JsProductAnalysis` holds. */
type AnalysisJson = {
  kind: ProductAnalyticsKind;
  /** A one-stage query on the event table that holds the analysis's filters. */
  base_query: DatasetQuery;
  date_range: string;
  counting: ProductAnalysisCounting;
  granularity: ProductAnalysisGranularity;
  "columns.person": Lib.ColumnUniqueKey;
  "columns.timestamp": Lib.ColumnUniqueKey;
  breakout: JsBreakoutClause | null;
  drill: AnalysisDrill | null;
  "display.settings": VisualizationSettings;
  "display.colors": Record<string, string>;
  "habit.active": JsAnalysisEvent | null;
  "habit.values": HabitAnalysisValues;
};

type StubAnalysis = {
  metadataProvider: Lib.MetadataProvider;
  json: AnalysisJson;
};

function wrap(stub: StubAnalysis): Analysis {
  const analysis: unknown = stub;
  // `Analysis` is opaque outside this module, and only `wrap` makes one.
  return analysis as Analysis;
}

function unwrap(analysis: Analysis): StubAnalysis {
  const stub: unknown = analysis;
  // Every `Analysis` comes from `wrap`.
  return stub as StubAnalysis;
}

/** The defaults that don't depend on the table. */
const CONTEXT_FREE_DEFAULTS = {
  date_range: "past90days",
  counting: "person" as const,
  granularity: "day" as const,
  breakout: null,
  drill: null,
  "display.settings": {},
  "display.colors": {},
  "habit.active": null,
  "habit.values": "count" as const,
};

export function fromJsAnalysis(
  metadataProvider: Lib.MetadataProvider,
  jsAnalysis: JsProductAnalysis,
): Analysis {
  const stored: unknown = jsAnalysis;
  // Not validated: the stub trusts the JSON to be an analysis it wrote.
  const json = stored as Partial<AnalysisJson> &
    Pick<
      AnalysisJson,
      "kind" | "base_query" | "columns.person" | "columns.timestamp"
    >;
  return wrap({
    metadataProvider,
    json: { ...CONTEXT_FREE_DEFAULTS, ...json },
  });
}

export function toJsAnalysis(analysis: Analysis): JsProductAnalysis {
  const json: unknown = unwrap(analysis).json;
  // `JsProductAnalysis` is opaque outside this module.
  return json as JsProductAnalysis;
}

function findColumnByName(
  query: Lib.Query,
  name: string,
): Lib.ColumnMetadata | undefined {
  return Lib.returnedColumns(query, STAGE_INDEX).find(
    (column) => Lib.displayInfo(query, STAGE_INDEX, column).name === name,
  );
}

/** Lib keeps the table's event settings in its metadata, which is a cljs map. */
function getEventSettings(
  tableMetadata: Lib.TableMetadata,
): EventTableSettings {
  const metadata: unknown = tableMetadata;
  let eventSettings: unknown;
  // A cljs map has a JS map's `forEach`, with keys that print like ":name".
  (metadata as Map<unknown, unknown>).forEach((value, key) => {
    if (String(key) === ":event-settings") {
      eventSettings = value;
    }
  });
  // Lib keeps them as the API gave them.
  return (eventSettings ?? {}) as EventTableSettings;
}

function getRoleColumnKey(
  query: Lib.Query,
  eventSettings: EventTableSettings,
  roleKey: "columns.person" | "columns.timestamp",
): Lib.ColumnUniqueKey {
  const name = eventSettings[roleKey];
  const column = name != null ? findColumnByName(query, name) : undefined;
  if (column === undefined) {
    throw new Error(`No column for ${roleKey} in the event table`);
  }
  return Lib.columnUniqueKey(column);
}

/** A new analysis of an event table, with every default. */
export function fromTableMetadata(
  metadataProvider: Lib.MetadataProvider,
  tableMetadata: Lib.TableMetadata,
  kind: ProductAnalyticsKind,
): Analysis {
  const eventSettings = getEventSettings(tableMetadata);
  const query = Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    tableMetadata,
  );
  return wrap({
    metadataProvider,
    json: {
      ...CONTEXT_FREE_DEFAULTS,
      kind,
      base_query: Lib.toJsQuery(query),
      "columns.person": getRoleColumnKey(
        query,
        eventSettings,
        "columns.person",
      ),
      "columns.timestamp": getRoleColumnKey(
        query,
        eventSettings,
        "columns.timestamp",
      ),
    },
  });
}

function fromJsEvent(event: JsAnalysisEvent | null): AnalysisEvent | null {
  if (event === null) {
    return null;
  }
  const conditions = event.conditions.map(Lib.fromJsFilterClause);
  return conditions.every((condition) => condition !== null)
    ? { name: event.name, conditions }
    : null;
}

function toJsEvent(event: AnalysisEvent | null): JsAnalysisEvent | null {
  return event !== null
    ? {
        name: event.name,
        conditions: event.conditions.map(Lib.toJsFilterClause),
      }
    : null;
}

export function displayInfo(analysis: Analysis): AnalysisDisplayInfo {
  const { json } = unwrap(analysis);
  const { base_query: _baseQuery, ...info } = json;
  return {
    ...info,
    breakout:
      json.breakout !== null ? Lib.fromJsBreakoutClause(json.breakout) : null,
    "habit.active": fromJsEvent(json["habit.active"]),
  };
}

export function updateAnalysis(
  analysis: Analysis,
  changes: AnalysisChanges,
): Analysis {
  const { metadataProvider, json } = unwrap(analysis);
  const {
    filters: newFilters,
    breakout,
    "habit.active": activeEvent,
    ...plainChanges
  } = changes;
  return wrap({
    metadataProvider,
    json: {
      ...json,
      ...plainChanges,
      ...(breakout !== undefined && {
        breakout: breakout !== null ? Lib.toJsBreakoutClause(breakout) : null,
      }),
      ...(activeEvent !== undefined && {
        "habit.active": toJsEvent(activeEvent),
      }),
      ...(newFilters !== undefined && {
        base_query: Lib.toJsQuery(
          newFilters.reduce(
            (query, newFilter) => Lib.filter(query, STAGE_INDEX, newFilter),
            eventQuery(analysis),
          ),
        ),
      }),
    },
  });
}

function getBaseQuery({ metadataProvider, json }: StubAnalysis): Lib.Query {
  return Lib.fromJsQuery(metadataProvider, json.base_query);
}

/** The query whose filters are the analysis's, for the filter pickers. */
export function filterQuery(analysis: Analysis): Lib.Query {
  return getBaseQuery(unwrap(analysis));
}

/** The query the breakout picker picks a column from. */
export function breakoutQuery(analysis: Analysis): Lib.Query {
  return getBaseQuery(unwrap(analysis));
}

/** A query on the event table without filters, to build events on. */
export function eventQuery(analysis: Analysis): Lib.Query {
  const query = getBaseQuery(unwrap(analysis));
  return Lib.filters(query, STAGE_INDEX).reduce(
    (newQuery, existingFilter) =>
      Lib.removeClause(newQuery, STAGE_INDEX, existingFilter),
    query,
  );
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

// Lib's planner, which takes Lib's own analysis.
function planQuery(analysis: Analysis): Lib.Query {
  const { metadataProvider, json } = unwrap(analysis);
  // eslint-disable-next-line @typescript-eslint/no-unsafe-call -- the cljs module has no types
  const libAnalysis: unknown = ML.analysis_from_js_analysis(
    metadataProvider,
    json,
  );
  // It's exported as a multimethod, which JS can only call with `call`.
  // eslint-disable-next-line @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-member-access -- the cljs module has no types
  return ML.analysis_compile_to_query.call(null, libAnalysis) as Lib.Query;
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
  return planQuery(
    updateAnalysis(analysis, {
      filters: Lib.filters(dateFilteredQuery, STAGE_INDEX),
    }),
  );
}
