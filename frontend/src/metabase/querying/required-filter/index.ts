import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { CardId } from "metabase-types/api";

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

/**
 * The id to send as `question-id` when a person runs or downloads an edit of `originalQuestion`: its id when it is
 * pre-existing for a Table with a rule, so the backend exempts the edit, and otherwise undefined.
 */
export function getPreExistingQuestionId(
  originalQuestion: Question | null | undefined,
): CardId | undefined {
  if (originalQuestion == null) {
    return undefined;
  }
  const storedQuery = originalQuestion.query();
  return Lib.isPreExistingQuestion(
    storedQuery,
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

export {
  RequiredFilterEmptyState,
  getRequiredFilterMessage,
} from "./components/RequiredFilterEmptyState";
export { DefaultFilterNote } from "./components/DefaultFilterNote";
