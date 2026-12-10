import { hasRequiredFeature } from "metabase/databases";
import {
  expressionModeSupportsClause,
  getClauseDefinition,
  getMBQLName,
  tokenAtPos,
} from "metabase/querying/expressions";
import { CALL } from "metabase/querying/expressions/pratt";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

export type HoveredFunction = {
  name: Lib.DefinedClauseName;
  from: number;
  to: number;
};

/** The function whose name is at `pos`, written as a call like `lower(`. */
export function getFunctionAtPos(
  source: string,
  pos: number,
): HoveredFunction | null {
  const token = tokenAtPos(source, pos);
  if (token?.type !== CALL) {
    return null;
  }
  const name = getMBQLName(token.text);
  if (name == null) {
    return null;
  }
  return { name, from: token.start, to: token.end };
}

/** True when the database and the expression mode support the function, so it has a reference. */
export function hasReference(
  name: Lib.DefinedClauseName,
  database: Pick<Database, "features"> | undefined,
  expressionMode: Lib.ExpressionMode,
) {
  return (
    database != null &&
    hasRequiredFeature(database, getClauseDefinition(name).requiresFeature) &&
    expressionModeSupportsClause(expressionMode, name)
  );
}
