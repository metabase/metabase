import * as Lib from "metabase-lib";

import type { NotebookEditorTarget } from "../NotebookEditorProvider";

function getEditableClauses(
  query: Lib.Query,
  stageIndex: number,
): Lib.Clause[] {
  return [
    ...Lib.expressions(query, stageIndex),
    ...Lib.filters(query, stageIndex),
    ...Lib.aggregations(query, stageIndex),
  ];
}

function countClauses(query: Lib.Query) {
  return Lib.stageIndexes(query).reduce(
    (count, stageIndex) =>
      count +
      getEditableClauses(query, stageIndex).length +
      Lib.breakouts(query, stageIndex).length +
      Lib.orderBys(query, stageIndex).length +
      Lib.joins(query, stageIndex).length,
    0,
  );
}

/**
 * Looks in every stage, because a removal can merge an empty first stage into the next
 * one, which moves clauses to another stage without changing their identity.
 */
function hasEditableClause(query: Lib.Query, clause: Lib.Clause) {
  return Lib.stageIndexes(query).some((stageIndex) =>
    getEditableClauses(query, stageIndex).some((otherClause) =>
      Lib.isSameClause(otherClause, clause),
    ),
  );
}

/** Whether `nextQuery` lost a clause that an editor with this `target` needs */
export function removesEditorTarget(
  nextQuery: Lib.Query,
  target: NotebookEditorTarget,
) {
  const clauses =
    target.type === "edit" ? [target.clause] : (target.dependsOn ?? []);
  return clauses.some((clause) => !hasEditableClause(nextQuery, clause));
}

/** Counts in every stage, so a stage merge, which only moves clauses, does not count. */
export function removesDependents(query: Lib.Query, nextQuery: Lib.Query) {
  return countClauses(query) - countClauses(nextQuery) > 1;
}
