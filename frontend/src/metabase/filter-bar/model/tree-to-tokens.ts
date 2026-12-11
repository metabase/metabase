import type { FilterBarAdapter, FilterBarTreeAdapter } from "../types";

import {
  type Token,
  type TokensByTree,
  applyImplicitAnds,
  boolOpToken,
  closeToken,
  openToken,
  pillToken,
} from "./tokens";
import {
  type BoolOp,
  type FilterTree,
  type FilterTrees,
  PRECEDENCE,
  isEmptyTree,
  isLeafTree,
} from "./tree";

export const join = <T>(
  parts: readonly (readonly T[])[],
  createSeparator: () => T,
): T[] =>
  parts.flatMap((part, index) =>
    index === 0 ? [...part] : [createSeparator(), ...part],
  );

const treeToTokens = <F>(
  node: FilterTree<F>,
  treeAdapter: FilterBarTreeAdapter<F>,
  parentType?: BoolOp,
): Token<F>[] => {
  if (isLeafTree(node)) {
    return [pillToken(node.filter, treeAdapter.toPill(node.filter))];
  }

  const children = node.children.filter((child) => !isEmptyTree(child));
  if (children.length === 1) {
    return treeToTokens(children[0], treeAdapter, parentType);
  }

  const tokens = join(
    children.map((child) => treeToTokens(child, treeAdapter, node.type)),
    () => boolOpToken(node.type),
  );
  const needsParens =
    parentType !== undefined && PRECEDENCE[node.type] < PRECEDENCE[parentType];

  return needsParens ? [openToken(), ...tokens, closeToken()] : tokens;
};

export const treesToTokens = <F>(
  trees: FilterTrees<F>,
  adapter: FilterBarAdapter<F>,
): TokensByTree<F> =>
  applyImplicitAnds(
    trees.map((tree, treeIndex) =>
      isEmptyTree(tree) ? [] : treeToTokens(tree, adapter.tree(treeIndex)),
    ),
  );
