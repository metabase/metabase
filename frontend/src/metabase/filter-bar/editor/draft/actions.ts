import type { Editor, Range } from "@tiptap/core";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { insertBoolOp } from "../commands";
import { getStageAt, placePill } from "../document";
import type { ExtensionContext } from "../extensions";
import { getPillToken } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";

import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
} from "./layout";
import {
  findDraftAt,
  findDraftStartingAt,
  getDraftRange,
  readDraft,
} from "./read";
import type {
  ColumnPart,
  DraftPick,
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

const commitFilter = <F>(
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
  return true;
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
  if (filter === null) {
    return true;
  }
  return commitFilter(
    context,
    editor,
    getDraftRange(draft),
    filter,
    targetStage,
  );
};

const pickColumn = <F>(
  { getAdapter, openExternalEditor }: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  draft: DraftPos | null,
  column: FilterColumn,
  targetStage: number,
) => {
  const operators = getAdapter().stage(targetStage).operators(column);
  if (operators === null) {
    editor.commands.deleteRange(range);
    openExternalEditor({ type: "new", column, pos: range.from, targetStage });
    return;
  }
  const columnPart: ColumnPart = { type: "column", column, targetStage };
  const parts = draft ? readDraft(draft) : null;
  if (!draft || !parts || !parts.edited) {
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

const pickOperator = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  draft: DraftPos,
  operator: FilterOperator,
) => {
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

export const onPickSuggestion = <F>(
  context: ExtensionContext<F>,
  editor: Editor,
  range: Range,
  item: DraftPick<F>,
) => {
  const { doc } = editor.state;
  const stage = getStageAt(doc, range.from);
  const draft = findDraftStartingAt(doc, range.from);
  match(item)
    .with({ type: "column" }, ({ column, targetStage }) =>
      pickColumn(context, editor, range, draft, column, targetStage ?? stage),
    )
    .with({ type: "filter" }, ({ filter }) =>
      commitFilter(context, editor, range, filter, stage),
    )
    .with(
      { type: "operator" },
      ({ operator }) => draft && pickOperator(context, editor, draft, operator),
    )
    .with({ type: "boolOp" }, ({ boolOp }) =>
      insertBoolOp(
        { chain: () => editor.chain(), state: editor.state, range },
        boolOp,
      ),
    )
    .exhaustive();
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
    openExternalEditor({
      type: "edit",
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
