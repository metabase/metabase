type LeafTree<F> = { type: "leaf"; filter: F };

export type FilterTree<F> =
  | LeafTree<F>
  | { type: "and"; children: readonly FilterTree<F>[] }
  | { type: "or"; children: readonly FilterTree<F>[] };

export type FilterStages<F> = readonly FilterTree<F>[];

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
