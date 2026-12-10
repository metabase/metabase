import { hasRequiredFeature } from "metabase/databases";
import {
  expressionModeSupportsClause,
  getClauseDefinition,
  getMBQLName,
  tokenAtPos,
} from "metabase/querying/expressions";
import { CALL } from "metabase/querying/expressions/pratt";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

export type HoveredFunction = {
  name: Lib.DefinedClauseName;
  from: number;
  to: number;
};

export function getFunctionAtPos(
  source: string,
  pos: number,
): HoveredFunction | null {
  const token = tokenAtPos(source, pos);
  if (token?.type !== CALL) {
    // Only a name written as a call, like `lower(`, counts.
    return null;
  }
  const name = getMBQLName(token.text);
  if (isEmpty(name)) {
    return null;
  }
  return { name, from: token.start, to: token.end };
}

export function hasReference(
  name: Lib.DefinedClauseName,
  database: Pick<Database, "features"> | undefined,
  expressionMode: Lib.ExpressionMode,
) {
  return (
    !isEmpty(database) &&
    hasRequiredFeature(database, getClauseDefinition(name).requiresFeature) &&
    expressionModeSupportsClause(expressionMode, name)
  );
}
