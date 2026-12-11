import type { FilterTree, FilterTrees } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { clearFilters } from "./query-to-trees";

const treeToClause = (
  tree: FilterTree<Lib.FilterClause>,
): Lib.FilterClause | Lib.ExpressionClause | null => {
  if (tree.type === "leaf") {
    return tree.filter;
  }
  const clauses = tree.children
    .map(treeToClause)
    .filter((clause) => clause !== null);
  if (clauses.length <= 1) {
    return clauses[0] ?? null;
  }
  return Lib.expressionClause(tree.type, clauses);
};

const treeToClauses = (tree: FilterTree<Lib.FilterClause>) => {
  const trees = tree.type === "and" ? tree.children : [tree];
  return trees.map(treeToClause).filter((clause) => clause !== null);
};

export const treesToQuery = (
  query: Lib.Query,
  trees: FilterTrees<Lib.FilterClause>,
): Lib.Query => {
  const filterQuery = Lib.ensureFilterStage(query);
  const emptyQuery = Lib.stageIndexes(filterQuery).reduce(
    clearFilters,
    filterQuery,
  );
  const nextQuery = trees.reduce(
    (query, tree, stageIndex) =>
      treeToClauses(tree).reduce(
        (query, clause) => Lib.filter(query, stageIndex, clause),
        query,
      ),
    emptyQuery,
  );
  return Lib.dropEmptyStages(nextQuery);
};
