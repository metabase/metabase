import type { Editor, Range } from "@tiptap/core";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { getTreeIndexAt, placePill } from "../document";
import type { ExtensionContext } from "../extensions";
import { getPillToken } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";

import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
  setDraftValues,
} from "./layout";
import {
  findDraftAt,
  findDraftStartingAt,
  getDraftRange,
  readDraft,
} from "./read";
import type {
  ColumnPart,
  DraftParts,
  DraftPos,
  DraftState,
  DraftStep,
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
  { getAdapter }: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  filter: F,
  targetTree: number,
) => {
  const token = pillToken(filter, getAdapter().tree(targetTree).toPill(filter));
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

export const commitDraft = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  draft: DraftPos,
) => {
  const { getAdapter } = context;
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
    ? getAdapter().tree(targetTree).toFilter({ column, operator, values })
    : null;
  if (filter) {
    commitFilter(context, editor, getDraftRange(draft), filter, targetTree);
  }
  return true;
};

/** Places the draft at its default step, and commits it if it takes no values */
const placeDraftParts = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  draft: DraftPos,
  parts: DraftParts,
) => {
  placeDraftInput(editor, draft, parts, null);
  const placedDraft = findDraftAt(editor.state.selection.$from);
  const takesNoValues =
    placedDraft !== undefined &&
    !readDraft(placedDraft).allowedSteps.includes("value");
  if (placedDraft && takesNoValues) {
    commitDraft(context, editor, placedDraft);
  }
};

export const pickColumn = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  column: FilterColumn,
  targetTree: number,
) => {
  const operators = context.getAdapter().tree(targetTree).operators(column);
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
  placeDraftParts(context, editor, draft, {
    column: columnPart,
    operator: keepsOperator ? parts.operator : null,
    values: keepsOperator ? parts.values : [],
  });
};

export const pickExternalEditor = <F>(
  { openExternalEditor }: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  externalEditor: string,
  targetTree: number,
) => {
  editor.commands.deleteRange(range);
  openExternalEditor({
    editor: externalEditor,
    // not `range.from`: the deletion can also remove a `then` left at the end
    pos: editor.state.selection.from,
    targetTree,
  });
};

export const pickOperator = <F>(
  context: ExtensionContext<F>,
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
  const keepsValues = previous?.valueKind === operator.valueKind;
  const values = keepsValues ? previousValues : [];
  placeDraftParts(context, editor, draft, {
    column,
    operator: { type: "operator", operator },
    values,
  });
};

export const editPill = <F>(
  { openExternalEditor }: ExtensionContext<F>,
  editor: Editor,
  pos: number,
  step: DraftStep | null = null,
) => {
  const node = editor.state.doc.nodeAt(pos);
  const token = isPillNode(node) ? getPillToken<F>(node) : null;
  if (!node || !token) {
    return false;
  }
  const targetTree = getTreeIndexAt(editor.state.doc, pos);
  if (token.content.type !== "parts") {
    const externalEditor = token.content.editor;
    if (!externalEditor) {
      return false;
    }
    openExternalEditor({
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

export const updateDraftValues = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  values: readonly unknown[],
  shouldCommit: boolean,
) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (!draft) {
    return;
  }
  setDraftValues(editor, draft, values);
  if (shouldCommit) {
    const updatedDraft = findDraftAt(editor.state.selection.$from);
    if (updatedDraft) {
      commitDraft(context, editor, updatedDraft);
    }
  }
};
