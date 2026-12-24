import type { Editor, Range } from "@tiptap/core";
import type { Transaction } from "@tiptap/pm/state";

import type { PillToken } from "../../model";
import {
  type FilterColumn,
  type FilterOperator,
  isPartsPillContent,
} from "../../types";
import { getContext } from "../context";
import { getTreeIndexAt, insertPill, placePill } from "../document";
import { getEditedPill, getPillToken, pillContent } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";

import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
} from "./layout";
import { getDraftPill, toPillToken } from "./pill";
import {
  findDraftAt,
  findDraftStartingAt,
  getCaretInput,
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
) =>
  placePill(editor, range, toPillToken(editor, filter, targetTree), targetTree);

export const commitDraft = (
  editor: Editor,
  draft: DraftPos,
  keepOpen = false,
) => {
  const parts = getCompleteParts(readDraft(draft));
  if (!parts) {
    return false;
  }
  const pill = getDraftPill(editor, draft, parts);
  if (pill) {
    const range = getDraftRange(draft);
    if (keepOpen) {
      upsertDraftPill(
        editor,
        range,
        pill,
        parts.targetTree,
        "value",
        getCaretInput(editor)?.index,
      );
    } else {
      placePill(editor, range, pill, parts.targetTree);
    }
  }
  return true;
};

type ExitDraftMode = "rollback" | "commit";

/**
 * Exits the draft state. In commit mode, a valid draft becomes a pill.
 * In rollback mode, the old pill version is restored (if available).
 * If neither is possible, the draft is deleted completely.
 */
export const exitDraft = (
  editor: Editor,
  transaction: Transaction,
  draft: DraftPos,
  mode: ExitDraftMode,
) => {
  const range = getDraftRange(draft);
  const parts = mode === "commit" ? getCompleteParts(readDraft(draft)) : null;
  const pill = parts ? getDraftPill(editor, draft, parts) : null;
  if (parts && pill) {
    insertPill(transaction, range, pill, parts.targetTree);
    return transaction;
  }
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

export const exitDraftAtCaret = (editor: Editor, mode: ExitDraftMode) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    editor.view.dispatch(exitDraft(editor, editor.state.tr, draft, mode));
  }
};

export const commitDraftAtCaret = (editor: Editor, keepOpen = false) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    commitDraft(editor, draft, keepOpen);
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
  const columnPart: ColumnPart = { type: "column", column, targetTree };
  const draft = findDraftStartingAt(editor.state.doc, range.from);
  if (!draft || !readDraft(draft).edited) {
    insertDraftWithColumn(editor, range, columnPart);
    return;
  }
  placeDraftInput(
    editor,
    draft,
    { column: columnPart, operator: null, values: [] },
    null,
  );
};

/**
 * Opens an external editor in place of the draft at `range`. A pill being edited stays in
 * the bar until the editor applies a filter. With `editsDraftPill`, the editor edits that
 * pill, otherwise it adds a new filter.
 */
export const pickExternalEditor = <F>(
  editor: Editor,
  range: Range,
  request: Omit<
    ExternalEditorRequest<F>,
    "pos" | "filter" | "isFromColumnList"
  >,
  { editsDraftPill = false }: { editsDraftPill?: boolean } = {},
) => {
  const { tr } = editor.state;
  const draft = findDraftStartingAt(tr.doc, range.from);
  const editedPill =
    editsDraftPill && draft && !isEmptyDraft(draft.node)
      ? getEditedPill<F>(draft.node)
      : null;
  editor.view.dispatch(
    draft
      ? exitDraft(editor, tr, draft, "rollback")
      : tr.delete(range.from, range.to),
  );
  // the deletion can also remove `then`s left at the end of the document
  const pos = Math.min(range.from, editor.state.doc.content.size);
  getContext<F>(editor).openExternalEditor(editor, {
    ...request,
    filter: editedPill?.filter,
    pos,
    isFromColumnList: true,
  });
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

const upsertDraftPill = <F>(
  editor: Editor,
  range: Range,
  pill: PillToken<F>,
  targetTree: number,
  step: DraftStep | null,
  inputIndex?: number,
) => {
  if (!isPartsPillContent(pill.content)) {
    return false;
  }
  const { column, operator, values } = pill.content.parts;
  return insertPillDraft(
    editor,
    range,
    pill,
    {
      column: { type: "column", column, targetTree },
      operator: { type: "operator", operator },
      values,
      inputIndex,
    },
    step,
  );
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
    getContext(editor).openExternalEditor(editor, {
      editor: externalEditor,
      filter: token.filter,
      pos,
      targetTree,
    });
    return true;
  }
  return upsertDraftPill(
    editor,
    { from: pos, to: pos + node.nodeSize },
    token,
    targetTree,
    step,
  );
};
