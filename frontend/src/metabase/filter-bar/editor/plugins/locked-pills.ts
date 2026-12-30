import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import type { IsFilterLocked } from "../../types";
import { getContext } from "../context";
import {
  ALLOW_LOCKED_CHANGE_META,
  getDocumentFiltersByTree,
} from "../document";

const isTreeTransitionAllowed = <F>(
  prevFilters: readonly F[],
  nextFilters: readonly F[],
  isLocked: IsFilterLocked<F>,
): boolean => {
  const previousLocked = prevFilters.filter((filter) =>
    isLocked(filter, prevFilters),
  );
  const remainingNext = [...nextFilters];
  const keepsEveryLockedPill = previousLocked.every((locked) => {
    const sameIndex = remainingNext.indexOf(locked);
    if (sameIndex !== -1) {
      remainingNext.splice(sameIndex, 1);
      return true;
    }
    const replacementIndex = remainingNext.findIndex((candidate) => {
      if (prevFilters.includes(candidate)) {
        return false;
      }
      const replacedTreeFilters = prevFilters.map((existing) =>
        existing === locked ? candidate : existing,
      );
      return isLocked(candidate, replacedTreeFilters);
    });
    if (replacementIndex === -1) {
      return false;
    }
    remainingNext.splice(replacementIndex, 1);
    return true;
  });
  if (!keepsEveryLockedPill) {
    return false;
  }
  const dropsAllSatisfyingFilters =
    previousLocked.length === 0 &&
    prevFilters.some((filter) => isLocked(filter, [filter])) &&
    !nextFilters.some((filter) => isLocked(filter, [filter]));
  if (dropsAllSatisfyingFilters) {
    return false;
  }
  return true;
};

/**
 * Prevents user edits and pill replacements from dropping a locked pill or
 * replacing it with a filter that no longer satisfies the tree's lock rule,
 * while allowing host document synchronization.
 */
export const createLockedPills = <F>() =>
  Extension.create({
    name: "lockedPills",
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          filterTransaction: (transaction, state) => {
            const allowLockedChange: unknown = transaction.getMeta(
              ALLOW_LOCKED_CHANGE_META,
            );
            if (!transaction.docChanged || allowLockedChange === true) {
              return true;
            }
            const adapter = getContext<F>(editor).getAdapter();
            const prevByTree = getDocumentFiltersByTree<F>(state.doc);
            const nextByTree = getDocumentFiltersByTree<F>(transaction.doc);
            return prevByTree.every((prevFilters, treeIndex) => {
              const isLocked = adapter.tree(treeIndex).isLocked;
              if (!isLocked || prevFilters.length === 0) {
                return true;
              }
              return isTreeTransitionAllowed(
                prevFilters,
                nextByTree[treeIndex] ?? [],
                isLocked,
              );
            });
          },
        }),
      ];
    },
  });
