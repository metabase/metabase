import * as Lib from "metabase-lib";

/**
 * Compares two queries by their clauses. The notebook can build a new query object for the
 * same question, for example when its layout changes.
 */
export function isSameQuery(query: Lib.Query, other: Lib.Query): boolean {
  return (
    query === other ||
    Lib.areQueriesEqual(Lib.toJsQuery(query), Lib.toJsQuery(other))
  );
}
