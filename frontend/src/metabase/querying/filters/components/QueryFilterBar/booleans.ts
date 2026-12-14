import { t } from "ttag";

import type { FilterOperator } from "metabase/filter-bar";
import { BOOLEAN_FILTER_VALUES } from "metabase/querying/common/constants";
import * as Lib from "metabase-lib";

import {
  getFilterClause,
  getFilterValue,
} from "../FilterPicker/BooleanFilterPicker/utils";

export const getBooleanOperatorGroups = (): FilterOperator[][] => [
  [
    {
      operator: "true",
      displayName: t`is true`,
      valueKind: "none",
      displayAsValue: true,
    },
    {
      operator: "false",
      displayName: t`is false`,
      valueKind: "none",
      displayAsValue: true,
    },
  ],
  [
    { operator: "is-null", displayName: t`is empty`, valueKind: "none" },
    { operator: "not-null", displayName: t`not empty`, valueKind: "none" },
  ],
];

const findBooleanOperator = (key: string) =>
  getBooleanOperatorGroups()
    .flat()
    .find(({ operator }) => operator === key);

/** Pill-displayable parts for a boolean filter */
export const readBooleanParts = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const column = Lib.booleanFilterParts(query, stageIndex, filter)?.column;
  if (!column) {
    return undefined;
  }
  const operator = findBooleanOperator(
    getFilterValue(query, stageIndex, filter),
  );
  return operator ? { column, operator, values: [] } : undefined;
};

export const buildBooleanFilterClause = (
  column: Lib.ColumnMetadata,
  key: string,
) => {
  const value = BOOLEAN_FILTER_VALUES.find((value) => value === key);
  return value ? getFilterClause(column, value) : null;
};
