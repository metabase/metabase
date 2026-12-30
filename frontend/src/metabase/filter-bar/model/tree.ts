type LeafTree<F> = { type: "leaf"; filter: F };

export type FilterTree<F> =
  | LeafTree<F>
  | { type: "and"; children: readonly FilterTree<F>[] }
  | { type: "or"; children: readonly FilterTree<F>[] };

export type FilterTrees<F> = readonly FilterTree<F>[];

export type BoolOp = Exclude<FilterTree<unknown>["type"], "leaf">;

export const PRECEDENCE: Record<BoolOp, number> = { or: 1, and: 2 };

export const emptyTree = <F>(): FilterTree<F> => ({
  type: "and",
  children: [],
});

export const isLeafTree = <F>(tree: FilterTree<F>): tree is LeafTree<F> =>
  tree.type === "leaf";

export const isEmptyTree = <F>(tree: FilterTree<F>): boolean =>
  !isLeafTree(tree) && tree.children.every(isEmptyTree);

export const getTreeFilters = <F>(tree: FilterTree<F>): F[] =>
  isLeafTree(tree) ? [tree.filter] : tree.children.flatMap(getTreeFilters);

export const removeFilter = <F>(
  tree: FilterTree<F>,
  filter: F,
): FilterTree<F> | null => {
  if (isLeafTree(tree)) {
    return tree.filter === filter ? null : tree;
  }
  const children = tree.children
    .map((child) => removeFilter(child, filter))
    .filter((child) => child !== null);
  const isAlwaysTrue =
    tree.type === "or"
      ? children.length < tree.children.length
      : children.length === 0;
  return isAlwaysTrue ? null : { type: tree.type, children };
};
