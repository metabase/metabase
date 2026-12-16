import { clamp } from "@mantine/hooks";
import { Extension, type Range } from "@tiptap/core";
import type { ResolvedPos } from "@tiptap/pm/model";
import {
  type EditorState,
  NodeSelection,
  Plugin,
  TextSelection,
  type Transaction,
} from "@tiptap/pm/state";

import { getTreeRangeAt } from "../document";
import { findDraftAt, getInputRange, getInputs } from "../draft/read";

const getAllowedRange = ($head: ResolvedPos): Range => {
  const draft = findDraftAt($head);
  if (!draft) {
    return getTreeRangeAt($head.doc, $head.pos);
  }
  return (
    getInputs(draft).find(
      ({ from, to }) => $head.pos >= from && $head.pos <= to,
    ) ?? getInputRange(draft)
  );
};

const boundSelection = (
  oldState: EditorState,
  state: EditorState,
): Transaction | null => {
  const { selection } = state;
  if (selection.empty || selection instanceof NodeSelection) {
    return null;
  }
  const range = getAllowedRange(oldState.selection.$head);
  const isInRange = selection.from >= range.from && selection.to <= range.to;
  if (isInRange) {
    return null;
  }
  return state.tr.setSelection(
    TextSelection.create(
      state.doc,
      clamp(selection.anchor, range.from, range.to),
      clamp(selection.head, range.from, range.to),
    ),
  );
};

/**
 * Clamps text selection to a draft field the caret is in, or, if outside a draft, to a tree.
 * This prevents illegal selections, like across a "and" (in a between operator) or across a "then"
 */
export const createSelectionBounds = () =>
  Extension.create({
    name: "selectionBounds",
    // before draft exit rules
    priority: 1200,
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: (transactions, oldState, state) => {
          const isSelectionOnly =
            transactions.some(({ selectionSet }) => selectionSet) &&
            oldState.doc === state.doc;
          return isSelectionOnly ? boundSelection(oldState, state) : null;
        },
      }),
    ],
  });
