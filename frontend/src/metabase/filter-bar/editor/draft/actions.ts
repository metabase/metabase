import type { Editor, Range } from "@tiptap/core";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { getTreeIndexAt, placePill } from "../document";
import { getPillToken } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";
import { getExtensionContext } from "../plugins/context";

import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
} from "./layout";
import { abandonDraft } from "./plugins/lifecycle";
import {
  findDraftAt,
  findDraftStartingAt,
  getDraftRange,
  readDraft,
} from "./read";
import type {
  ColumnPart,
  DraftPos,
  DraftState,
  DraftStep,
  ExternalEditorRequest,
} from "./types";

const splitList = (text: string) =>
  text
    .split(",")
    .map((value) => value.trim())
    .filter((value) => value !== "");

export const addListValues = (values: readonly unknown[], text: string) => {
  const texts = new Set(values.map(String));
  const added = splitList(text).filter((value) => !texts.has(value));
  return [...values, ...new Set(added)];
};

export const commitFilter = <F>(
  editor: Editor,
  range: Range,
  filter: F,
  targetTree: number,
) => {
  const adapter = getExtensionContext<F>(editor).getAdapter();
  const token = pillToken(filter, adapter.tree(targetTree).toPill(filter));
  placePill(editor, range, token, targetTree);
};

const getCompleteParts = (draft: DraftState) => {
  const {
    column,
    operator: operatorPart,
    step,
    allowedSteps,
    text,
    values,
  } = draft;
  const isAtLastStep = step === allowedSteps.at(-1);
  if (!column || !operatorPart || !isAtLastStep) {
    return null;
  }
  const { operator } = operatorPart;
  return {
    column: column.column,
    targetTree: column.targetTree,
    operator,
    values:
      operator.valueKind === "multi" ? addListValues(values, text) : values,
  };
};

export const getValueStep = (draft: DraftState) =>
  draft.step === "value" ? getCompleteParts(draft) : null;

export const commitDraft = (editor: Editor, draft: DraftPos) => {
  const adapter = getExtensionContext(editor).getAdapter();
  const parts = getCompleteParts(readDraft(draft));
  if (!parts) {
    return false;
  }
  const { column, targetTree, operator, values } = parts;
  const hasValues = match(operator.valueKind)
    .with("none", () => true)
    .with(
      "range",
      () => values.length === 2 && values.every((value) => value !== ""),
    )
    .otherwise(() => values.length > 0);
  const filter = hasValues
    ? adapter.tree(targetTree).toFilter({ column, operator, values })
    : null;
  if (filter) {
    commitFilter(editor, getDraftRange(draft), filter, targetTree);
  }
  return true;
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
  const adapter = getExtensionContext(editor).getAdapter();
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
    draft ? abandonDraft(tr, draft) : tr.delete(range.from, range.to),
  );
  // the deletion can also remove `then`s left at the end of the document
  const pos = Math.min(range.from, editor.state.doc.content.size);
  getExtensionContext<F>(editor).openExternalEditor({ ...request, pos });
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
    getExtensionContext(editor).openExternalEditor({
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
