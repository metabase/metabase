import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

export type RequiredFilterState = {
  /** False while a person edits a saved question that predates the Table's rule. */
  isEnforced: boolean;
  /** The violation that blocks a run, or null. A question whose query is its stored query runs as stored and is never blocked. */
  violation: Lib.RequiredFilterViolation | null;
};

/**
 * The required filter rule as it applies to `question`, where `originalQuestion` is the saved question that a person
 * edits, or null for a new question.
 */
export function getRequiredFilterState(
  question: Question,
  originalQuestion: Question | null | undefined,
): RequiredFilterState {
  const query = question.query();
  const isEnforced =
    originalQuestion == null ||
    !Lib.isPreExistingQuestion(
      query,
      originalQuestion.card().created_at,
      originalQuestion.query(),
    );
  const runsAsStored =
    question.isSaved() &&
    originalQuestion != null &&
    !question.isQueryDirtyComparedTo(originalQuestion);

  return {
    isEnforced,
    violation:
      isEnforced && !runsAsStored ? Lib.requiredFilterViolation(query) : null,
  };
}

/** Whether `filter` is the required filter, which a person can change but not remove. */
export function isLockedRequiredFilter(
  state: RequiredFilterState | undefined,
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): boolean {
  return (
    state?.isEnforced === true &&
    Lib.isRequiredFilterClause(query, stageIndex, filter)
  );
}

export function getRequiredColumnName(
  query: Lib.Query,
  violation: Lib.RequiredFilterViolation,
): string {
  return Lib.displayInfo(query, 0, violation.column).displayName;
}
