import { hasRequiredFeature } from "metabase/databases";
import { memoize } from "metabase/utils/memoize";
import { isNotNull } from "metabase/utils/types";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import {
  AGGREGATION_FUNCTIONS,
  CLAUSE_ALIASES,
  EXPRESSION_FUNCTIONS,
  type MBQLClauseDefinition,
  type MBQLClauseFunctionConfig,
  MBQL_CLAUSES,
} from "metabase-lib";
import type { Database } from "metabase-types/api";

export function isDefinedClause(name: string): name is Lib.DefinedClauseName {
  return name in MBQL_CLAUSES;
}

export function getClauseDefinition(
  name: Lib.DefinedClauseName,
): MBQLClauseFunctionConfig;
export function getClauseDefinition(
  name: string,
): MBQLClauseFunctionConfig | undefined;
export function getClauseDefinition(
  name: string,
): MBQLClauseFunctionConfig | undefined {
  if (!isDefinedClause(name)) {
    return undefined;
  }

  const defn: MBQLClauseDefinition = MBQL_CLAUSES[name];
  const args = defn.args();

  return {
    name,
    argType(index) {
      return args[index]?.type;
    },
    ...defn,
    hasOptions: Boolean(defn.hasOptions),
    multiple: Boolean(defn.multiple),
    args,
    aliases: CLAUSE_ALIASES[name] ?? [],
  };
}

/**
 * Whether the clause takes a trailing `"discrete"` argument as its percentile
 * type. It takes no other option word.
 */
export function takesPercentileType(name: string): boolean {
  return name === "median" || name === "percentile";
}

const EXPRESSION_TO_MBQL_NAME = new Map(
  Object.entries(MBQL_CLAUSES).map(([mbql, { displayName }]) => [
    // case-insensitive
    displayName.toLowerCase(),
    // Unjustified type cast. FIXME
    mbql as Lib.DefinedClauseName,
  ]),
);

export function getMBQLName(
  expressionName: string,
): Lib.DefinedClauseName | undefined {
  // case-insensitive
  return EXPRESSION_TO_MBQL_NAME.get(expressionName.trim().toLowerCase());
}

// The cache is keyed on the expression mode, of which there are four, so it
// cannot grow with anything the user does.
// eslint-disable-next-line metabase/no-module-level-memoize
export const clausesForMode = memoize((expressionMode: Lib.ExpressionMode) => {
  const base =
    expressionMode === "aggregation"
      ? AGGREGATION_FUNCTIONS
      : EXPRESSION_FUNCTIONS;

  return Object.keys(base)
    .map(getClauseDefinition)
    .filter(isNotNull)
    .filter(function excludeOffsetInFilterExpressions(clause) {
      const isOffset = clause.name === "offset";
      const isFilterExpression = expressionMode === "filter";
      return !isOffset || !isFilterExpression;
    })
    .sort((a, b) => a.name.localeCompare(b.name));
});

export function isClauseSupported(
  name: Lib.DefinedClauseName,
  database: Pick<Database, "features">,
) {
  return hasRequiredFeature(
    database,
    getClauseDefinition(name).requiresFeature,
  );
}

export function getSupportedClauses({
  expressionMode,
  database,
}: {
  expressionMode: Lib.ExpressionMode;
  database?: Pick<Database, "features"> | null;
}) {
  return clausesForMode(expressionMode)
    .filter(
      (clause) =>
        !isEmpty(database) && isClauseSupported(clause.name, database),
    )
    .filter(function disableOffsetInFilterExpressions(clause) {
      const isOffset = clause.name === "offset";
      const isFilterExpression = expressionMode === "filter";
      const isOffsetInFilterExpression = isOffset && isFilterExpression;
      return !isOffsetInFilterExpression;
    })
    .sort((a, b) => a.name.localeCompare(b.name))
    .sort((a, b) => a.name.localeCompare(b.name));
}
