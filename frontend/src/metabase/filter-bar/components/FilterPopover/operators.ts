import type { DraftPick } from "../../editor";
import type { FilterOperator, FilterOperatorGroup } from "../../types";
import { findExact, isMatch } from "../SuggestionList/search";
import type { SuggestionGroup } from "../SuggestionList/utils";

const hasSymbolKey = (operator: FilterOperator) =>
  /^[^a-z]+$/i.test(operator.operator);

const getSearchTerms = (operator: FilterOperator) =>
  hasSymbolKey(operator)
    ? [operator.displayName, operator.operator]
    : [operator.displayName];

export const findOperators = (
  operators: readonly FilterOperator[],
  query: string,
) =>
  operators.filter((operator) =>
    getSearchTerms(operator).some((term) => isMatch(term, query)),
  );

export const getOperatorSuggestions = <F>(
  groups: readonly FilterOperatorGroup[],
  query: string,
): SuggestionGroup<DraftPick<F>>[] =>
  groups
    .map((group) => findOperators(group, query))
    .filter((group) => group.length > 0)
    .map((group) => ({
      key: `operators:${group[0].operator}`,
      rows: group.map((operator) => ({
        type: "item",
        key: `operator:${operator.operator}`,
        label: operator.displayName,
        hint: hasSymbolKey(operator) ? operator.operator : undefined,
        value: { type: "operator", operator },
      })),
    }));

export const findExactOperator = (
  operators: readonly FilterOperator[],
  query: string,
) => {
  const search = query.trim().toLowerCase();
  const byKey = operators.find(
    (operator) => hasSymbolKey(operator) && operator.operator === search,
  );
  return (
    byKey ?? findExact(operators, (operator) => operator.displayName, query)
  );
};
