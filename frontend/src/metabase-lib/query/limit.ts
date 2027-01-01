/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import * as ML from "cljs/metabase.lib.limit";

import type { Limit, Query } from "./types";

export function currentLimit(query: Query, stageIndex: number): Limit {
  return ML.current_limit(query, stageIndex);
}

export function limit(query: Query, stageIndex: number, limit: Limit): Query {
  return ML.limit(query, stageIndex, limit);
}

/**
 * Whether the rows of the last stage are aggregated. The backend applies a
 * different maximum number of rows to such queries.
 */
export function isAggregatedOutput(query: Query): boolean {
  return ML.aggregated_output_QMARK_(query);
}

export function hasLimit(query: Query, stageIndex: number) {
  const limit = currentLimit(query, stageIndex);
  return typeof limit === "number" && limit >= 0;
}
