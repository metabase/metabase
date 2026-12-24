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
import type { DraftPos } from "../draft/types";

/**
 * Transaction meta that ProseMirror sets on a selection made with a pointer (a
 * click or a drag). Only such selections can take the caret out of a draft.
 */
export const POINTER_META = "pointer";

const isInRange = ({ from, to }: Range, range: Range) =>
  from >= range.from && to <= range.to;

const isPosInRange = (pos: number, range: Range) =>
  pos >= range.from && pos <= range.to;

const getAllowedRange = (
  $head: ResolvedPos,
  draft: DraftPos | undefined,
): Range => {
  if (!draft) {
    return getTreeRangeAt($head.doc, $head.pos);
  }
  return (
    getInputs(draft).find((range) => isPosInRange($head.pos, range)) ??
    getInputRange(draft)
  );
};

/** Is caret free to move to pos? */
const isCaretFree = (
  transactions: readonly Transaction[],
  draft: DraftPos | undefined,
  pos: number,
) =>
  !draft ||
  transactions.some((transaction) => transaction.getMeta(POINTER_META)) ||
  getInputs(draft).some((input) => isPosInRange(pos, input));

const boundSelection = (
  transactions: readonly Transaction[],
  oldState: EditorState,
  state: EditorState,
): Transaction | null => {
  const isSelectionOnly =
    transactions.some(({ selectionSet }) => selectionSet) &&
    oldState.doc === state.doc;
  if (!isSelectionOnly) {
    return null;
  }

  const { selection } = state;
  if (selection instanceof NodeSelection) {
    return null;
  }

  const { $head } = oldState.selection;
  const draft = findDraftAt($head);
  const isFree =
    selection.empty && isCaretFree(transactions, draft, selection.head);
  if (isFree) {
    return null;
  }
  const range = getAllowedRange($head, draft);
  if (isInRange(selection, range)) {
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
 * Clamps caret/selection to within the current draft field.
 * When outside a draft, clamps selection to a tree.
 *
 * This is the desired editing UX, but it also prevents illegal selections, like across an "and"
 * (in a between operator) or across a "then".
 */
export const createSelectionBounds = () =>
  Extension.create({
    name: "selectionBounds",
    // before draft exit rules
    priority: 1200,
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: boundSelection,
      }),
    ],
  });
