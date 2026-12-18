import type { TableSchema } from "../data-schema";

import type {
  AnyQueryDefinition,
  DefinedQuery,
  MetabaseQueryDefinition,
  MetabaseQueryOptions,
  RequireAggregationsForBreakouts,
  RequireGroupedOrderByNames,
} from "./types";

/**
 * Defines a data app query: the question `entityId` names, with the `columns`
 * it returns. The dev preview runs the question from its YAML file in the
 * app's repository, and a production build runs the one the instance has.
 */
export function defineQuery<const TQuery extends MetabaseQueryDefinition>(
  // A clause here would do nothing: the question holds the query's clauses.
  query: TQuery &
    Record<Exclude<keyof TQuery, keyof MetabaseQueryDefinition>, never>,
): TQuery & DefinedQuery;
/**
 * Defines the query of an app built for Metabase 65 or 66: a table of its
 * `metabase.schema.ts` and clauses, or a saved question. The dev preview runs
 * the query on its `source`, and a production build runs the question
 * `entityId` names.
 *
 * @deprecated Name the question by `entityId` and list the `columns` it
 * returns. `mb data-app generate-queries` generates these definitions from the
 * app's question files.
 */
export function defineQuery<
  TEntity extends TableSchema | undefined = undefined,
  TSchema = unknown,
  const TQuery = MetabaseQueryOptions<TEntity, TSchema>,
>(
  query: TQuery &
    (TQuery extends MetabaseQueryOptions<TEntity, TSchema>
      ? TQuery extends { source: unknown }
        ? RequireAggregationsForBreakouts<TQuery> &
            RequireGroupedOrderByNames<TQuery>
        : unknown
      : MetabaseQueryOptions<TEntity, TSchema>),
): TQuery & DefinedQuery;
export function defineQuery<TQuery extends AnyQueryDefinition>(
  query: TQuery,
): TQuery & DefinedQuery {
  // `DefinedQuery` has no runtime member, so the object is returned as is; the
  // cast only adds the mark that the query hooks require.
  return query as TQuery & DefinedQuery;
}
