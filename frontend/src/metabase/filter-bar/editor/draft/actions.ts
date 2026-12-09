import type { Editor, Range } from "@tiptap/core";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { getStageAt, placePill } from "../document";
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
import type { ColumnPart, DraftPos, DraftState, DraftStep } from "./types";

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
  targetStage: number,
) => {
  const token = pillToken(
    filter,
    getAdapter().stage(targetStage).toPill(filter),
  );
  placePill(editor, range, token, targetStage);
};

export const getValueStep = (draft: DraftState) => {
  const { column, operator: operatorPart, step, text, values } = draft;
  if (!column || !operatorPart || step !== "value") {
    return null;
  }
  const { operator } = operatorPart;
  return {
    column: column.column,
    targetStage: column.targetStage,
    operator,
    values:
      operator.valueKind === "multi" ? addListValues(values, text) : values,
  };
};

export const commitDraft = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  draft: DraftPos,
) => {
  const { getAdapter } = context;
  const step = getValueStep(readDraft(draft));
  if (!step) {
    return false;
  }
  const { column, targetStage, operator, values } = step;
  const hasValues = match(operator.valueKind)
    .with("none", () => true)
    .with(
      "range",
      () => values.length === 2 && values.every((value) => value !== ""),
    )
    .otherwise(() => values.length > 0);
  const filter = hasValues
    ? getAdapter().stage(targetStage).toFilter({ column, operator, values })
    : null;
  if (filter) {
    commitFilter(context, editor, getDraftRange(draft), filter, targetStage);
  }
  return true;
};

export const pickColumn = <F>(
  { getAdapter }: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  column: FilterColumn,
  targetStage: number,
) => {
  const operators = getAdapter().stage(targetStage).operators(column);
  const columnPart: ColumnPart = { type: "column", column, targetStage };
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
    keepsOperator ? "value" : "operator",
  );
};

export const pickExternalEditor = <F>(
  { openExternalEditor }: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  externalEditor: string,
  targetStage: number,
) => {
  editor.commands.deleteRange(range);
  openExternalEditor({
    editor: externalEditor,
    pos: range.from,
    targetStage,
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
  placeDraftInput(
    editor,
    draft,
    { column, operator: { type: "operator", operator }, values },
    "value",
  );
  if (operator.valueKind === "none") {
    const placedDraft = findDraftAt(editor.state.selection.$from);
    if (placedDraft) {
      commitDraft(context, editor, placedDraft);
    }
  }
};

export const editPill = <F>(
  { openExternalEditor }: ExtensionContext<F>,
  editor: Editor,
  pos: number,
  step: DraftStep = "value",
) => {
  const node = editor.state.doc.nodeAt(pos);
  const token = isPillNode(node) ? getPillToken<F>(node) : null;
  if (!node || !token) {
    return false;
  }
  const targetStage = getStageAt(editor.state.doc, pos);
  if (token.content.type !== "parts") {
    const externalEditor = token.content.editor;
    if (!externalEditor) {
      return false;
    }
    openExternalEditor({
      editor: externalEditor,
      filter: token.filter,
      pos,
      targetStage,
    });
    return true;
  }
  const { column, operator, values } = token.content.parts;
  return insertPillDraft(
    editor,
    { from: pos, to: pos + node.nodeSize },
    token,
    {
      column: { type: "column", column, targetStage },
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
