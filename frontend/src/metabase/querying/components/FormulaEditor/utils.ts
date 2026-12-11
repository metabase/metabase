import { format } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

import type {
  FormulaPosition,
  FormulaRename,
  NamedExpression,
  StageExpression,
} from "./types";

const DEFAULT_FORMULA_NAME_MAX_LENGTH = 40;
const DEFAULT_FORMULA_NAME_ELLIPSIS = "…";
const UNIQUE_NAME_SUFFIX = /^ \(\d+\)$/;

export function getDefaultFormulaName(source: string): string {
  const name = source
    .replace(/\[([^\]]*)\]?/g, "$1")
    .replace(/\s+/g, " ")
    .trim();
  return name.length > DEFAULT_FORMULA_NAME_MAX_LENGTH
    ? `${name.slice(0, DEFAULT_FORMULA_NAME_MAX_LENGTH - 1).trimEnd()}${DEFAULT_FORMULA_NAME_ELLIPSIS}`
    : name;
}

export function isDefaultFormulaName(name: string, formula: string): boolean {
  const defaultName = getDefaultFormulaName(formula);
  return (
    name === defaultName ||
    (name.startsWith(defaultName) &&
      UNIQUE_NAME_SUFFIX.test(name.slice(defaultName.length)))
  );
}

export function getFormulaColumns(
  query: Lib.Query,
  stageIndex: number,
  expressionMode: Lib.ExpressionMode,
  expressionIndex?: number,
) {
  if (expressionMode === "aggregation") {
    return Lib.aggregableColumns(query, stageIndex, expressionIndex);
  }
  if (expressionMode === "filter") {
    return Lib.filterableColumns(query, stageIndex);
  }
  return Lib.expressionableColumns(query, stageIndex, expressionIndex);
}

/** Finds a custom column again in a later version of its query. */
export function findExpression(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause,
): StageExpression | undefined {
  const expressions = Lib.expressions(query, stageIndex);
  const index = expressions.findIndex((expression) =>
    Lib.isSameClause(expression, clause),
  );
  return index >= 0 ? { clause: expressions[index], index } : undefined;
}

type StageFormula = {
  clause: Lib.ExpressionClause | Lib.AggregationClause;
  name: string;
};

function formatFormula(
  query: Lib.Query,
  stageIndex: number,
  clause: StageFormula["clause"],
): Promise<string | null> {
  return format(clause, { query, stageIndex, printWidth: Infinity }).catch(
    () => null,
  );
}

async function isGeneratedFormulaName(
  query: Lib.Query,
  stageIndex: number,
  { clause, name }: StageFormula,
): Promise<boolean> {
  const formula = await formatFormula(query, stageIndex, clause);
  return formula != null && isDefaultFormulaName(name, formula);
}

/** The name made from the formula, or null when the current name still describes it. */
async function getNextFormulaName(
  query: Lib.Query,
  stageIndex: number,
  { clause, name }: StageFormula,
): Promise<string | null> {
  const formula = await formatFormula(query, stageIndex, clause);
  return formula == null || isDefaultFormulaName(name, formula)
    ? null
    : getDefaultFormulaName(formula);
}

function getExpressionFormula(
  query: Lib.Query,
  stageIndex: number,
  index: number,
): (StageFormula & { clause: Lib.ExpressionClause }) | null {
  const clause = Lib.expressions(query, stageIndex).at(index);
  return clause
    ? { clause, name: Lib.displayInfo(query, stageIndex, clause).displayName }
    : null;
}

function getAggregationFormula(
  query: Lib.Query,
  stageIndex: number,
  index: number,
): (StageFormula & { clause: Lib.AggregationClause }) | null {
  const clause = Lib.aggregations(query, stageIndex).at(index);
  if (!clause) {
    return null;
  }
  const { displayName, isNamed } = Lib.displayInfo(query, stageIndex, clause);
  return isNamed ? { clause, name: displayName } : null;
}

async function findGeneratedFormulaIndexes(
  query: Lib.Query,
  stageIndex: number,
  count: number,
  getFormula: (
    query: Lib.Query,
    stageIndex: number,
    index: number,
  ) => StageFormula | null,
): Promise<number[]> {
  const indexes = Array.from({ length: count }, (_, index) => index);
  const isGenerated = await Promise.all(
    indexes.map((index) => {
      const formula = getFormula(query, stageIndex, index);
      return formula
        ? isGeneratedFormulaName(query, stageIndex, formula)
        : false;
    }),
  );
  return indexes.filter((index) => isGenerated[index]);
}

async function renameStageFormulas(
  query: Lib.Query,
  nextQuery: Lib.Query,
  stageIndex: number,
  keptFormula: FormulaPosition | undefined,
): Promise<{ query: Lib.Query; renamedExpressions: FormulaRename[] }> {
  const isKept = (type: FormulaPosition["type"], index: number) =>
    keptFormula?.type === type && keptFormula.index === index;
  const [generatedExpressionIndexes, generatedAggregationIndexes] =
    await Promise.all([
      findGeneratedFormulaIndexes(
        query,
        stageIndex,
        Lib.expressions(query, stageIndex).length,
        getExpressionFormula,
      ),
      findGeneratedFormulaIndexes(
        query,
        stageIndex,
        Lib.aggregations(query, stageIndex).length,
        getAggregationFormula,
      ),
    ]);
  const expressionIndexes = generatedExpressionIndexes.filter(
    (index) => !isKept("expression", index),
  );
  const aggregationIndexes = generatedAggregationIndexes.filter(
    (index) => !isKept("aggregation", index),
  );
  const renames = new Map<number, FormulaRename>();
  let currentQuery = nextQuery;
  // a rename changes the text of the formulas that refer to the renamed one, which can come before it
  let isRenamed = true;
  while (isRenamed) {
    isRenamed = false;
    for (const index of expressionIndexes) {
      const formula = getExpressionFormula(currentQuery, stageIndex, index);
      const name =
        formula &&
        (await getNextFormulaName(currentQuery, stageIndex, formula));
      if (formula && name != null) {
        const nextName = getUniqueExpressionName(
          currentQuery,
          stageIndex,
          name,
        );
        currentQuery = Lib.replaceClause(
          currentQuery,
          stageIndex,
          formula.clause,
          Lib.withExpressionName(formula.clause, nextName),
        );
        renames.set(index, {
          stageIndex,
          name: renames.get(index)?.name ?? formula.name,
          nextName,
        });
        isRenamed = true;
      }
    }
  }
  // an aggregation can refer to a later aggregation of the stage
  isRenamed = true;
  while (isRenamed) {
    isRenamed = false;
    for (const index of aggregationIndexes) {
      const formula = getAggregationFormula(currentQuery, stageIndex, index);
      const name =
        formula &&
        (await getNextFormulaName(currentQuery, stageIndex, formula));
      if (formula && name != null) {
        currentQuery = Lib.replaceClause(
          currentQuery,
          stageIndex,
          formula.clause,
          Lib.withExpressionName(formula.clause, name),
        );
        isRenamed = true;
      }
    }
  }
  return { query: currentQuery, renamedExpressions: [...renames.values()] };
}

function getStageNumber(query: Lib.Query, stageIndex: number): number {
  return stageIndex < 0 ? Lib.stageCount(query) + stageIndex : stageIndex;
}

/**
 * Renames the formulas of the stage and of later stages whose names were generated from their
 * text in `query` and no longer match their text in `nextQuery`. A rename can change the text of
 * other formulas, so it repeats until no name changes. `keptFormula` keeps its name.
 * Formulas are matched by index: `nextQuery` must keep each formula of these stages at its index.
 * Returns the renamed custom columns, each with its name before the rename.
 *
 * When the renames fail, returns `nextQuery` unchanged, so the user's change stays.
 */
export async function renameDependentFormulas(
  query: Lib.Query,
  nextQuery: Lib.Query,
  stageIndex: number,
  keptFormula?: FormulaPosition,
): Promise<{ query: Lib.Query; renamedExpressions: FormulaRename[] }> {
  try {
    return await renameStagesFormulas(
      query,
      nextQuery,
      stageIndex,
      keptFormula,
    );
  } catch (error) {
    console.error(error);
    return { query: nextQuery, renamedExpressions: [] };
  }
}

async function renameStagesFormulas(
  query: Lib.Query,
  nextQuery: Lib.Query,
  stageIndex: number,
  keptFormula: FormulaPosition | undefined,
): Promise<{ query: Lib.Query; renamedExpressions: FormulaRename[] }> {
  const firstStageNumber = getStageNumber(query, stageIndex);
  const stageCount = Math.min(Lib.stageCount(query), Lib.stageCount(nextQuery));
  let currentQuery = nextQuery;
  const renamedExpressions: FormulaRename[] = [];
  // a stage refers to the columns of the stage before it, so the earlier stages go first
  for (
    let stageNumber = firstStageNumber;
    stageNumber < stageCount;
    stageNumber++
  ) {
    const result = await renameStageFormulas(
      query,
      currentQuery,
      stageNumber,
      stageNumber === firstStageNumber ? keptFormula : undefined,
    );
    currentQuery = result.query;
    renamedExpressions.push(...result.renamedExpressions);
  }
  return { query: currentQuery, renamedExpressions };
}

/**
 * When `nextQuery` replaced the aggregation `clause` and gave it a new name, renames the dependent
 * formulas by the rules of `renameDependentFormulas`. Otherwise returns `nextQuery`.
 */
export async function renameAggregationDependents(
  query: Lib.Query,
  nextQuery: Lib.Query,
  stageIndex: number,
  clause: Lib.AggregationClause,
): Promise<{ query: Lib.Query; renamedExpressions: FormulaRename[] }> {
  const index = Lib.aggregations(query, stageIndex).findIndex((aggregation) =>
    Lib.isSameClause(aggregation, clause),
  );
  const nextClause =
    index >= 0 ? Lib.aggregations(nextQuery, stageIndex).at(index) : undefined;
  const isRenamed =
    nextClause != null &&
    Lib.displayInfo(query, stageIndex, clause).displayName !==
      Lib.displayInfo(nextQuery, stageIndex, nextClause).displayName;
  if (!isRenamed) {
    return { query: nextQuery, renamedExpressions: [] };
  }
  return renameDependentFormulas(query, nextQuery, stageIndex, {
    type: "aggregation",
    index,
  });
}

function findFormula(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause | Lib.AggregationClause,
): FormulaPosition | undefined {
  const expressionIndex = Lib.expressions(query, stageIndex).findIndex(
    (expression) => Lib.isSameClause(expression, clause),
  );
  if (expressionIndex >= 0) {
    return { type: "expression", index: expressionIndex };
  }
  const aggregationIndex = Lib.aggregations(query, stageIndex).findIndex(
    (aggregation) => Lib.isSameClause(aggregation, clause),
  );
  return aggregationIndex >= 0
    ? { type: "aggregation", index: aggregationIndex }
    : undefined;
}

/**
 * Gives a custom column or an aggregation the name that the user chose. The formulas that refer
 * to it follow the rules of `renameDependentFormulas`. The renamed custom columns include this
 * one, when it is a custom column.
 */
export async function renameFormula(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause | Lib.AggregationClause,
  name: string,
): Promise<{ query: Lib.Query; renamedExpressions: FormulaRename[] }> {
  const { displayName } = Lib.displayInfo(query, stageIndex, clause);
  const nextQuery = Lib.replaceClause(
    query,
    stageIndex,
    clause,
    Lib.withExpressionName(clause, name),
  );
  if (name === displayName) {
    return { query: nextQuery, renamedExpressions: [] };
  }
  const formula = findFormula(query, stageIndex, clause);
  const result = await renameDependentFormulas(
    query,
    nextQuery,
    stageIndex,
    formula,
  );
  return {
    query: result.query,
    renamedExpressions: [
      ...(formula?.type === "expression"
        ? [
            {
              stageIndex: getStageNumber(query, stageIndex),
              name: displayName,
              nextName: name,
            },
          ]
        : []),
      ...result.renamedExpressions,
    ],
  };
}

/**
 * Replaces a custom column with an edited formula, and returns the custom column's new name.
 *
 * A custom name stays. A name generated from the formula follows the new formula, unless it
 * still describes it. The formulas that refer to the custom column follow the same rule.
 * The renamed custom columns include the edited one.
 */
export async function editExpression(
  query: Lib.Query,
  stageIndex: number,
  expression: Lib.ExpressionClause,
  { name: sourceName, clause }: NamedExpression,
  hasCustomName: boolean,
): Promise<{
  query: Lib.Query;
  name: string;
  renamedExpressions: FormulaRename[];
}> {
  const { displayName } = Lib.displayInfo(query, stageIndex, expression);
  const name =
    hasCustomName || isDefaultFormulaName(displayName, sourceName)
      ? displayName
      : getUniqueExpressionName(query, stageIndex, sourceName);
  const editedQuery = Lib.replaceClause(
    query,
    stageIndex,
    expression,
    Lib.withExpressionName(clause, name),
  );
  if (name === displayName) {
    return { query: editedQuery, name, renamedExpressions: [] };
  }
  const result = await renameDependentFormulas(
    query,
    editedQuery,
    stageIndex,
    findFormula(query, stageIndex, expression),
  );
  return {
    query: result.query,
    name,
    renamedExpressions: [
      {
        stageIndex: getStageNumber(query, stageIndex),
        name: displayName,
        nextName: name,
      },
      ...result.renamedExpressions,
    ],
  };
}
