import type { FilterStages, FilterTree } from "metabase/filter-bar";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

export const clearFilters = (query: Lib.Query, stageIndex: number) =>
  Lib.filters(query, stageIndex).reduce(
    (query, filter) => Lib.removeClause(query, stageIndex, filter),
    query,
  );

// Lib has no way to turn a Filterable into a FilterClause other than adding it to a query and reading it back
export const toFilterClause = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.Filterable,
): Lib.FilterClause => {
  const filterQuery = Lib.filter(
    clearFilters(query, stageIndex),
    stageIndex,
    filter,
  );
  return checkNotNull(Lib.filters(filterQuery, stageIndex).at(0));
};

const filterToTree = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): FilterTree<Lib.FilterClause> => {
  const { operator, args } = Lib.expressionParts(query, stageIndex, filter);
  return operator === "and" || operator === "or"
    ? {
        type: operator,
        children: args.map((arg) =>
          filterToTree(
            query,
            stageIndex,
            toFilterClause(query, stageIndex, Lib.expressionClause(arg)),
          ),
        ),
      }
    : { type: "leaf", filter };
};

export const queryToStages = (
  query: Lib.Query,
): FilterStages<Lib.FilterClause> =>
  Lib.stageIndexes(query).map((stageIndex) => ({
    type: "and",
    children: Lib.filters(query, stageIndex).map((filter) =>
      filterToTree(query, stageIndex, filter),
    ),
  }));
