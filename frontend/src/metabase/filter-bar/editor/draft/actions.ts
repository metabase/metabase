import type { Editor, Range } from "@tiptap/core";
import { TextSelection, type Transaction } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { getContext } from "../context";
import { getTreeIndexAt, insertAtTree, placePill } from "../document";
import { getEditedPill, getPillToken, pillContent } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";

import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
} from "./layout";
import {
  findDraftAt,
  findDraftStartingAt,
  getCompleteParts,
  getDraftRange,
  isEmptyDraft,
  readDraft,
} from "./read";
import type {
  ColumnPart,
  DraftPos,
  DraftStep,
  ExternalEditorRequest,
} from "./types";

export const commitFilter = <F>(
  editor: Editor,
  range: Range,
  filter: F,
  targetTree: number,
) => {
  const adapter = getContext<F>(editor).getAdapter();
  const token = pillToken(filter, adapter.tree(targetTree).toPill(filter));
  placePill(editor, range, token, targetTree);
};

/**
 * Puts the draft's pill in place of the draft, when the draft is a complete and
 * valid filter. Returns the position after the pill, or null otherwise.
 */
const insertDraftPill = <F>(
  editor: Editor,
  transaction: Transaction,
  draft: DraftPos,
) => {
  const parts = getCompleteParts(readDraft(draft));
  if (!parts) {
    return null;
  }
  const { column, targetTree, operator, values } = parts;
  const hasValues = match(operator.valueKind)
    .with("none", () => true)
    .with(
      "range",
      () => values.length === 2 && values.every((value) => value !== ""),
    )
    .otherwise(() => values.length > 0);
  const adapter = getContext<F>(editor).getAdapter().tree(targetTree);
  const filter = hasValues
    ? adapter.toFilter({ column, operator, values })
    : null;
  if (!filter) {
    return null;
  }
  const token = pillToken(filter, adapter.toPill(filter));
  const node = transaction.doc.type.schema.nodeFromJSON(pillContent(token));
  const pos = insertAtTree(transaction, getDraftRange(draft), node, targetTree);
  return pos + node.nodeSize;
};

export const commitDraft = (editor: Editor, draft: DraftPos) => {
  if (!getCompleteParts(readDraft(draft))) {
    return false;
  }
  const { tr } = editor.state;
  const end = insertDraftPill(editor, tr, draft);
  if (end !== null) {
    editor.view.dispatch(tr.setSelection(TextSelection.create(tr.doc, end)));
  }
  return true;
};

type RemoveDraftMode = "rollback" | "commit";

/**
 * Exits the draft state. In commit mode, a valid draft becomes a pill.
 * In rollback mode, the old pill version is restored (if available).
 * If neither is possible, the draft is deleted completely.
 */
export const removeDraft = (
  editor: Editor,
  transaction: Transaction,
  draft: DraftPos,
  mode: RemoveDraftMode,
) => {
  const isCommitted =
    mode === "commit" && insertDraftPill(editor, transaction, draft) !== null;
  if (isCommitted) {
    return transaction;
  }
  const range = getDraftRange(draft);
  const editedPill = getEditedPill(draft.node);
  if (!editedPill || isEmptyDraft(draft.node)) {
    return transaction.delete(range.from, range.to);
  }
  return transaction.replaceWith(
    range.from,
    range.to,
    transaction.doc.type.schema.nodeFromJSON(pillContent(editedPill)),
  );
};

/** Removes the draft at the caret, as `removeDraft` does */
export const removeDraftAtCaret = (editor: Editor, mode: RemoveDraftMode) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    editor.view.dispatch(removeDraft(editor, editor.state.tr, draft, mode));
  }
};

export const pickColumn = (
  editor: Editor,
  range: Range,
  column: FilterColumn,
  targetTree: number,
) => {
  if (column.editor) {
    pickExternalEditor(editor, range, {
      editor: column.editor,
      column,
      targetTree,
    });
    return;
  }
  const adapter = getContext(editor).getAdapter();
  const operators = adapter.tree(targetTree).operators(column);
  const columnPart: ColumnPart = { type: "column", column, targetTree };
  const draft = findDraftStartingAt(editor.state.doc, range.from);
  const parts = draft ? readDraft(draft) : null;
  if (!draft || !parts?.edited) {
    insertDraftWithColumn(editor, range, columnPart);
    return;
  }
  const previous = parts.operator?.operator;
  const keepsOperator = operators
    .flat()
    .some(({ operator }) => operator === previous?.operator);
  placeDraftInput(
    editor,
    draft,
    {
      column: columnPart,
      operator: keepsOperator ? parts.operator : null,
      values: keepsOperator ? parts.values : [],
    },
    null,
  );
};

/** Opens an external editor in place of the draft at `range`. A pill being edited stays in the bar until the editor applies a filter. */
export const pickExternalEditor = <F>(
  editor: Editor,
  range: Range,
  request: Omit<ExternalEditorRequest<F>, "pos" | "filter">,
) => {
  const { tr } = editor.state;
  const draft = findDraftStartingAt(tr.doc, range.from);
  editor.view.dispatch(
    draft
      ? removeDraft(editor, tr, draft, "rollback")
      : tr.delete(range.from, range.to),
  );
  // the deletion can also remove `then`s left at the end of the document
  const pos = Math.min(range.from, editor.state.doc.content.size);
  getContext<F>(editor).openExternalEditor({ ...request, pos });
};

export const pickOperator = (
  editor: Editor,
  range: Range,
  operator: FilterOperator,
) => {
  const draft = findDraftStartingAt(editor.state.doc, range.from);
  if (!draft) {
    return;
  }
  const {
    column,
    operator: operatorPart,
    values: previousValues,
  } = readDraft(draft);
  const previous = operatorPart?.operator;
  // picker values are opaque to the Bar, so only the operator that picked them keeps them
  const keepsValues =
    previous?.valueKind === operator.valueKind &&
    (operator.valueKind !== "picker" ||
      previous.operator === operator.operator);
  const values = keepsValues ? previousValues : [];
  placeDraftInput(
    editor,
    draft,
    { column, operator: { type: "operator", operator }, values },
    null,
  );
  const placedDraft = findDraftAt(editor.state.selection.$from);
  const takesNoValues =
    placedDraft !== undefined &&
    !readDraft(placedDraft).allowedSteps.includes("value");
  if (placedDraft && takesNoValues) {
    commitDraft(editor, placedDraft);
  }
};

export const editPill = (
  editor: Editor,
  pos: number,
  step: DraftStep | null = null,
) => {
  const node = editor.state.doc.nodeAt(pos);
  const token = isPillNode(node) ? getPillToken(node) : null;
  if (!node || !token) {
    return false;
  }
  const targetTree = getTreeIndexAt(editor.state.doc, pos);
  if (token.content.type !== "parts") {
    const externalEditor = token.content.editor;
    if (!externalEditor) {
      return false;
    }
    getContext(editor).openExternalEditor({
      editor: externalEditor,
      filter: token.filter,
      pos,
      targetTree,
    });
    return true;
  }
  const { column, operator, values } = token.content.parts;
  return insertPillDraft(
    editor,
    { from: pos, to: pos + node.nodeSize },
    token,
    {
      column: { type: "column", column, targetTree },
      operator: { type: "operator", operator },
      values,
    },
    step,
  );
};
