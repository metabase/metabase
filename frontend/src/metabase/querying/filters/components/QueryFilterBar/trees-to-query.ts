import {
  type FilterTree,
  type FilterTrees,
  emptyTree,
} from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { replaceFilters } from "./query-to-trees";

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

/** The trees that become the top-level filters of a stage, in their order */
export const getTopLevelTrees = (tree: FilterTree<Lib.FilterClause>) =>
  (tree.type === "and" ? tree.children : [tree]).filter(
    (child) => treeToClause(child) !== null,
  );

const treeToClauses = (tree: FilterTree<Lib.FilterClause>) =>
  getTopLevelTrees(tree)
    .map(treeToClause)
    .filter((clause) => clause !== null);

export const replaceStageFilters = (
  query: Lib.Query,
  stageIndex: number,
  tree: FilterTree<Lib.FilterClause>,
): Lib.Query => replaceFilters(query, stageIndex, treeToClauses(tree));

export const treesToQuery = (
  query: Lib.Query,
  stageIndexes: number[],
  trees: FilterTrees<Lib.FilterClause>,
): Lib.Query => {
  // The bar returns the trees in the order it got them from queryToTrees, so a tree belongs to the stage at the same position in stageIndexes.
  // The position is not the stage index: for stageIndexes [1] the tree at 0 holds the filters of stage 1.
  // It can return fewer trees than it got, e.g. none after Clear. A stage without a tree has no filters.
  const nextQuery = stageIndexes.reduce((query, stageIndex, index) => {
    return replaceStageFilters(
      query,
      stageIndex,
      trees.at(index) ?? emptyTree(),
    );
  }, query);
  return Lib.dropEmptyStages(nextQuery);
};
