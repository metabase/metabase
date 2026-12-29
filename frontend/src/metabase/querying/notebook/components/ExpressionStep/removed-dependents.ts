import * as Lib from "metabase-lib";

import type { NotebookStep } from "../../types";
import { getQuestionSteps } from "../../utils/steps";
import type {
  NotebookEditor,
  NotebookEditorTarget,
} from "../NotebookEditorProvider";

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

function getTargetClauses(
  query: Lib.Query,
  target: NotebookEditorTarget,
): Lib.Clause[] {
  if (target.type === "edit") {
    return [target.clause];
  }
  return target.filterStageIndex !== undefined
    ? Lib.filters(query, target.filterStageIndex)
    : [];
}

export function removesEditorTarget(
  query: Lib.Query,
  nextQuery: Lib.Query,
  target: NotebookEditorTarget,
) {
  return getTargetClauses(query, target).some(
    (clause) => !hasEditableClause(nextQuery, clause),
  );
}

export function removesEditorStep(
  step: NotebookStep,
  nextQuery: Lib.Query,
  editor: NotebookEditor,
) {
  // A stage merge can keep the clause but unmount the editor keyed by its old step.
  const nextStep = getQuestionSteps(
    step.question.setQuery(nextQuery),
    Lib.databaseDisplayInfo(nextQuery) ?? undefined,
    { [editor.stepId]: true },
  ).find(({ id }) => id === editor.stepId);
  if (!nextStep) {
    return true;
  }
  const clauses = getEditableClauses(nextStep.query, nextStep.stageIndex);
  return getTargetClauses(step.query, editor.target).some(
    (clause) => !clauses.some((other) => Lib.isSameClause(other, clause)),
  );
}

/** Counts in every stage, so a stage merge, which only moves clauses, does not count. */
export function removesDependents(query: Lib.Query, nextQuery: Lib.Query) {
  return countClauses(query) - countClauses(nextQuery) > 1;
}
