import type { DefinedQuery, MetabaseQueryDefinition } from "./types";

/**
 * Defines a data app query: the question `entityId` names, with the `columns`
 * it returns. The dev preview runs the question from its YAML file in the
 * app's repository, and a production build runs the one the instance has.
 */
export function defineQuery<const TQuery extends MetabaseQueryDefinition>(
  query: TQuery,
): TQuery & DefinedQuery {
  // `DefinedQuery` has no runtime member, so the object is returned as is; the
  // cast only adds the mark that the query hooks require.
  return query as TQuery & DefinedQuery;
}
