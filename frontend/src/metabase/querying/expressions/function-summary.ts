import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getClauseDefinition } from "./clause";

export type FunctionSummaryOptions = {
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
};

/** The first sentence of a function's description, as plain text. */
export function getFunctionSummary(
  name: Lib.DefinedClauseName,
  { database, reportTimezone }: FunctionSummaryOptions,
) {
  const description = getClauseDefinition(name).description?.(
    database ?? {},
    reportTimezone,
  );
  return description
    ?.split(/(?<=\.)\s/)[0]
    .replace(/[`$]/g, "")
    .trim();
}
