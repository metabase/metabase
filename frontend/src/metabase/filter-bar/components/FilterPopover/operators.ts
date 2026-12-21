import type { DraftPick } from "../../editor";
import type { FilterOperator, FilterOperatorGroup } from "../../types";

import { findExact, isMatch } from "./SuggestionList/search";
import type { SuggestionGroup } from "./SuggestionList/utils";

const hasSymbolKey = (operator: FilterOperator) =>
  /^[^a-z]+$/i.test(operator.operator);

const getMenuLabel = (operator: FilterOperator) =>
  operator.menuLabel ?? operator.displayName;

const getSearchTerms = (operator: FilterOperator) => [
  getMenuLabel(operator),
  ...(operator.menuLabel ? [operator.displayName] : []),
  ...(hasSymbolKey(operator) ? [operator.operator] : []),
];

export const findOperators = (
  operators: readonly FilterOperator[],
  query: string,
) =>
  operators.filter((operator) =>
    getSearchTerms(operator).some((term) => isMatch(term, query)),
  );

const toOperatorGroup = <F>(
  group: readonly FilterOperator[],
  query: string,
  current?: FilterOperator,
): SuggestionGroup<DraftPick<F>> | null => {
  const operators = findOperators(group, query);
  return operators.length > 0
    ? {
        key: `operators:${operators[0].operator}`,
        rows: operators.map((operator) => ({
          type: "item",
          key: `operator:${operator.operator}`,
          label: getMenuLabel(operator),
          hint: hasSymbolKey(operator) ? operator.operator : undefined,
          isActive: operator.operator === current?.operator,
          value: { type: "operator", operator },
        })),
      }
    : null;
};

const findExactOperator = (
  operators: readonly FilterOperator[],
  query: string,
) => {
  const search = query.trim().toLowerCase();
  const byKey = operators.find(
    (operator) => hasSymbolKey(operator) && operator.operator === search,
  );
  return (
    byKey ??
    findExact(operators, getMenuLabel, query) ??
    findExact(operators, (operator) => operator.displayName, query)
  );
};

export const getOperatorSuggestions = <F>(
  groups: readonly FilterOperatorGroup[],
  query: string,
  current?: FilterOperator,
) => {
  const exact = findExactOperator(groups.flat(), query);
  return {
    step: "operator" as const,
    groups: groups
      .map((group) => toOperatorGroup<F>(group, query, current))
      .filter((group) => group !== null),
    exact: exact ? { type: "operator" as const, operator: exact } : null,
  };
};
