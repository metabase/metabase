import type { FilterTree, FilterTrees } from "metabase/filter-bar";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

// Lib has no way to replace all filters of a stage other than removing and adding them one by one
export const replaceFilters = (
  query: Lib.Query,
  stageIndex: number,
  newFilters: Lib.Filterable[],
): Lib.Query => {
  // Lib merges an emptied first stage into the next one, which moves the later stages.
  // A temporary limit keeps the stage in place while it has no filters.
  const stageLimit = Lib.currentLimit(query, stageIndex);
  const queryWithoutStageFilters = Lib.filters(query, stageIndex).reduce(
    (query, filter) => Lib.removeClause(query, stageIndex, filter),
    Lib.limit(query, stageIndex, stageLimit ?? 1),
  );
  const nextQuery = newFilters.reduce(
    (query, filter) => Lib.filter(query, stageIndex, filter),
    queryWithoutStageFilters,
  );
  return Lib.limit(nextQuery, stageIndex, stageLimit);
};

// Lib has no way to turn a Filterable into a FilterClause other than adding it to a query and reading it back
export const toFilterClause = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.Filterable,
): Lib.FilterClause => {
  const filterQuery = replaceFilters(query, stageIndex, [filter]);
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

export const queryToTrees = (
  query: Lib.Query,
  stageIndexes: number[],
): FilterTrees<Lib.FilterClause> =>
  stageIndexes.map((stageIndex) => ({
    type: "and",
    children: Lib.filters(query, stageIndex).map((filter) =>
      filterToTree(query, stageIndex, filter),
    ),
  }));
