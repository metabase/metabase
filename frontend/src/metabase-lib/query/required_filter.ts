/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- the cljs exports are untyped */
import * as ML from "cljs/metabase.lib.js";
import type { TableRequiredFilterDefault } from "metabase-types/api";

import type {
  ColumnMetadata,
  ExpressionClause,
  FilterClause,
  Query,
  TableMetadata,
} from "./types";

/** A query starts from `table` and has no first-stage filter on `column`, the Table's required field. */
export type RequiredFilterViolation = {
  table: TableMetadata;
  column: ColumnMetadata;
};

/**
 * Adds the default segment and the required filter with its default value to a new query that starts from a Table.
 * `needsValue` is set when the rule has no default value, and the query then has no required filter.
 * Call it once, when the query is created: it adds the segment again to a query that a person removed it from.
 */
export function applyNewQueryDefaults(query: Query): {
  query: Query;
  needsValue: RequiredFilterViolation | null;
} {
  return ML.apply_new_query_defaults(query);
}

/**
 * Adds the required filter with its default value to a query that starts from a Table, and no default segment.
 * `needsValue` is set when the rule has no default value, and the query then has no required filter.
 */
export function applyRequiredFilterDefault(query: Query): {
  query: Query;
  needsValue: RequiredFilterViolation | null;
} {
  return ML.apply_required_filter_default(query);
}

/**
 * The MBQL filter clause for a Table's required filter `defaultValue` on `column`, or `null` when it does not fit.
 */
export function requiredFilterDefaultClause(
  column: ColumnMetadata,
  defaultValue: TableRequiredFilterDefault,
): ExpressionClause | null {
  return ML.required_filter_default_clause(column, defaultValue);
}

export function requiredFilterViolation(
  query: Query,
): RequiredFilterViolation | null {
  return ML.required_filter_violation(query);
}

/** Whether `filter` is the one filter that keeps `query` within its Table's required filter rule. */
export function isRequiredFilterClause(
  query: Query,
  stageIndex: number,
  filter: FilterClause,
): boolean {
  return ML.required_filter_clause_QMARK_(query, stageIndex, filter);
}

/**
 * Whether a saved question created at `createdAt`, whose stored query is `storedQuery`, predates the required filter
 * rule of the Table that `query` starts from, and so is exempt from it.
 */
export function isPreExistingQuestion(
  query: Query,
  createdAt: string | undefined,
  storedQuery: Query,
): boolean {
  return ML.pre_existing_question_QMARK_(query, createdAt, storedQuery);
}
