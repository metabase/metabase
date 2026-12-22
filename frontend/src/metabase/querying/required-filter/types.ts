import type * as Lib from "metabase-lib";

export type RequiredFilterState = {
  /** False while a person edits a saved question that predates the Table's rule. */
  isEnforced: boolean;
  /** The violation that blocks a run, or null. A question whose query is its stored query runs as stored and is never blocked. */
  violation: Lib.RequiredFilterViolation | null;
};

export type TableQueryWithRequiredFilter =
  | {
      type: "query";
      query: Lib.Query;
      /** The display name of the default filter that was added, or null when none was added. */
      defaultFilterName: string | null;
    }
  | {
      type: "needs-value";
      /** The query as given, with no required filter. */
      query: Lib.Query;
      violation: Lib.RequiredFilterViolation;
    };
