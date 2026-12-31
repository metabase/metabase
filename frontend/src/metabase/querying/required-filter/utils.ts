import { c } from "ttag";

import { getSaveAsNewRequiredFilterViolation } from "metabase/common/components/SaveQuestionForm/util";
import { getSavedCardId } from "metabase/querying/run-query";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { CardId } from "metabase-types/api";

import type {
  RequiredFilterState,
  TableQueryWithRequiredFilter,
} from "./types";

function getEnforcedRequiredFilterViolation(
  question: Question,
  originalQuestion: Question | null | undefined,
): { isEnforced: boolean; violation: Lib.RequiredFilterViolation | null } {
  const query = question.query();
  const isEnforced =
    originalQuestion == null ||
    !Lib.isPreExistingQuestion(
      query,
      originalQuestion.card().created_at,
      originalQuestion.query(),
    );
  return {
    isEnforced,
    violation: isEnforced ? Lib.requiredFilterViolation(query) : null,
  };
}

/**
 * The required filter rule as it applies to `question`, where `originalQuestion` is the saved question that a person
 * edits, or null for a new question.
 */
export function getRequiredFilterState(
  question: Question,
  originalQuestion: Question | null | undefined,
): RequiredFilterState {
  const { isEnforced, violation } = getEnforcedRequiredFilterViolation(
    question,
    originalQuestion,
  );
  if (violation == null) {
    return { isEnforced, violation: null };
  }
  const savedCardId = question.isSaved()
    ? question.id()
    : getRequiredFilterStoredCardId({ question, originalQuestion });
  const runsAsStored =
    savedCardId !== undefined &&
    originalQuestion != null &&
    !question.isQueryDirtyComparedTo(originalQuestion);

  return {
    isEnforced: true,
    violation: runsAsStored ? null : violation,
  };
}

type GetRequiredFilterStoredCardIdOpts = {
  question: Question;
  originalQuestion: Question | null | undefined;
};

/**
 * The saved card id to fall back to when an unsaved display-only edit of
 * `originalQuestion` keeps an unchanged query that would otherwise be rejected
 * by an enforced required filter on `/api/dataset`, or undefined otherwise.
 */
export function getRequiredFilterStoredCardId({
  question,
  originalQuestion,
}: GetRequiredFilterStoredCardIdOpts): CardId | undefined {
  if (
    question.isSaved() ||
    originalQuestion == null ||
    !originalQuestion.isSaved() ||
    originalQuestion.display() === "pivot" ||
    question.isQueryDirtyComparedTo(originalQuestion)
  ) {
    return undefined;
  }
  const { violation } = getEnforcedRequiredFilterViolation(
    question,
    originalQuestion,
  );
  return violation != null
    ? getSavedCardId(question, originalQuestion.id())
    : undefined;
}

/**
 * The required filter violation that blocks saving `question` — overwriting `originalQuestion` when it is a writable
 * saved question, or creating a new question otherwise. An unmodified copy of a saved question is exempt because
 * `POST /api/card` treats `source_card_id` with an unchanged stored query as a copy.
 */
export function getSaveRequiredFilterViolation({
  question,
  originalQuestion,
}: {
  question: Question;
  originalQuestion: Question | null | undefined;
}): Lib.RequiredFilterViolation | null {
  const canOverwrite =
    originalQuestion != null &&
    originalQuestion.type() === "question" &&
    originalQuestion.canWrite();
  if (canOverwrite) {
    if (
      originalQuestion.isSaved() &&
      !question.isQueryDirtyComparedTo(originalQuestion)
    ) {
      return null;
    }
    return getRequiredFilterState(question, originalQuestion).violation;
  }

  return getSaveAsNewRequiredFilterViolation({ question, originalQuestion });
}

/**
 * The id to send as `question-id` when a person runs or downloads an edit of `originalQuestion`: its id when it is
 * pre-existing for the starting Table of `currentQuestion` (or `originalQuestion` when omitted), so the backend
 * exempts the edit, and otherwise undefined.
 */
export function getPreExistingQuestionId(
  originalQuestion: Question | null | undefined,
  currentQuestion?: Question | null,
): CardId | undefined {
  if (originalQuestion == null) {
    return undefined;
  }
  const storedQuery = originalQuestion.query();
  const query = currentQuestion?.query() ?? storedQuery;
  return Lib.isPreExistingQuestion(
    query,
    originalQuestion.card().created_at,
    storedQuery,
  )
    ? originalQuestion.id()
    : undefined;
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

/** Names the Table and the field of a required filter that has no default value. */
export function getRequiredFilterMessage(
  query: Lib.Query,
  violation: Lib.RequiredFilterViolation,
): string {
  const tableName = Lib.displayInfo(query, 0, violation.table).displayName;
  const fieldName = Lib.displayInfo(query, 0, violation.column).displayName;
  return c("{0} is a table name and {1} is a column name")
    .t`Queries on ${tableName} need a filter on ${fieldName}, and it has no default value.`;
}

/**
 * Adds the required filter with its default value to `query`, a query a surface builds on a Table, and never the
 * default segment. Returns "needs-value" when the rule has no default value: the surface then sends no query.
 */
export function withRequiredFilterDefault(
  query: Lib.Query,
): TableQueryWithRequiredFilter {
  const { query: defaulted, needsValue } =
    Lib.applyRequiredFilterDefault(query);
  if (needsValue) {
    return { type: "needs-value", query, violation: needsValue };
  }
  // Lib returns the query it was given when it adds no filter.
  if (defaulted === query) {
    return { type: "query", query, defaultFilterName: null };
  }
  const defaultFilter = Lib.filters(defaulted, 0).find((filter) =>
    Lib.isRequiredFilterClause(defaulted, 0, filter),
  );
  return {
    type: "query",
    query: defaulted,
    defaultFilterName: defaultFilter
      ? Lib.displayInfo(defaulted, 0, defaultFilter).displayName
      : null,
  };
}
