import { c } from "ttag";

import type { IsFilterLocked } from "metabase/filter-bar";
import {
  type RequiredFilterState,
  getRequiredColumnName,
} from "metabase/querying/required-filter";
import * as Lib from "metabase-lib";

import type { ExpressionWidgetProps } from "../../../components/expressions";

import { replaceFilters, toFilterClause } from "./query-to-trees";

export type StageRequiredFilterChecker = {
  isLockedFilter: IsFilterLocked<Lib.FilterClause>;
  validateClause: NonNullable<ExpressionWidgetProps["validateClause"]>;
};

export const createStageRequiredFilterChecker = (
  query: Lib.Query,
  stageIndex: number,
  requiredFilter: RequiredFilterState | undefined,
): StageRequiredFilterChecker | null => {
  if (requiredFilter?.isEnforced !== true || stageIndex !== 0) {
    return null;
  }
  const unfilteredStageQuery = replaceFilters(query, 0, []);
  const violation = Lib.requiredFilterViolation(unfilteredStageQuery);
  if (violation === null) {
    return null;
  }
  const requiredColumnName = getRequiredColumnName(
    unfilteredStageQuery,
    violation,
  );
  const cache = new WeakMap<Lib.FilterClause, boolean>();
  const satisfies = (filter: Lib.FilterClause): boolean => {
    const cached = cache.get(filter);
    if (cached !== undefined) {
      return cached;
    }
    const result =
      Lib.requiredFilterViolation(
        Lib.filter(unfilteredStageQuery, 0, filter),
      ) === null;
    cache.set(filter, result);
    return result;
  };
  return {
    isLockedFilter: (filter, treeFilters) =>
      satisfies(filter) && treeFilters.filter(satisfies).length === 1,
    validateClause: (clause) =>
      satisfies(toFilterClause(unfilteredStageQuery, 0, clause))
        ? null
        : new Error(
            c("{0} is a column name")
              .t`Filter must include ${requiredColumnName}.`,
          ),
  };
};
