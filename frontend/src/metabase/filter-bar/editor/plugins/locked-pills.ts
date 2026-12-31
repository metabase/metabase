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
 * Transaction-level guard for locked pills. Individual UI/key handlers hide the
 * remove button and block single-pill Backspace/Delete and column switching,
 * while this plugin catches any remaining document mutations that would drop or
 * invalidate a locked pill—such as deleting/cutting/typing/pasting over a range
 * selection (`Cmd+A` + `Backspace`, `Cmd+X`), drag-and-drop, or replacing a
 * locked pill via an external editor with a filter that no longer satisfies the
 * lock rule. Transactions marked with `ALLOW_LOCKED_CHANGE_META` (host sync and
 * Clear all filters) bypass the check.
 */
export const createLockedPills = <F>() =>
  Extension.create({
    name: "lockedPills",
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          filterTransaction: (transaction, state) => {
            const allowLockedChange =
              transaction.getMeta(ALLOW_LOCKED_CHANGE_META) === true;
            if (!transaction.docChanged || allowLockedChange) {
              return true;
            }
            const adapter = getContext<F>(editor).getAdapter();
            const prevByTree = getDocumentFiltersByTree<F>(state.doc);
            const nextByTree = getDocumentFiltersByTree<F>(transaction.doc);
            return prevByTree.every((prevFilters, treeIndex) => {
              if (prevFilters.length === 0) {
                return true;
              }
              return isTreeTransitionAllowed(
                prevFilters,
                nextByTree[treeIndex] ?? [],
                adapter.tree(treeIndex).isLockedFilter,
              );
            });
          },
        }),
      ];
    },
  });
