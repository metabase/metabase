import type { Editor, Range } from "@tiptap/core";
import { NodeSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { pillToken } from "../../model";
import type { FilterColumn, FilterOperator } from "../../types";
import { insertBoolOp } from "../commands";
import { getStageAt, placePill } from "../document";
import type { ExtensionContext } from "../extensions";
import { getPillToken } from "../nodes/nodes";
import { isPillNode } from "../nodes/types";

import {
  columnDraftContent,
  insertDraft,
  insertPillDraft,
  placeDraftInput,
  setDraftValues,
} from "./layout";
import {
  findDraftAt,
  findDraftStartingAt,
  getCaretInput,
  getDraftRange,
  getInputRange,
  readDraft,
} from "./read";
import type { ColumnPart, DraftPick, DraftPos, DraftStep } from "./types";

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

// FIXME: unwrap. IIFE is just to avoid git diffs confusion, to be fixed in a separate PR
const draftActions = (() => {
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

  const getValueStep = (draft: DraftPos) => {
    const {
      column: columnPart,
      operator: operatorPart,
      step,
      text,
      values,
    } = readDraft(draft);
    if (!columnPart || !operatorPart || step !== "value") {
      return null;
    }
    const { operator } = operatorPart;
    return {
      column: columnPart.column,
      targetStage: columnPart.targetStage,
      operator,
      values:
        operator.valueKind === "multi" ? addListValues(values, text) : values,
    };
  };

  const commitDraft = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
    draft: DraftPos,
  ) => {
    const step = getValueStep(draft);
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
    if (!hasValues) {
      return true;
    }
    const filter = context
      .getAdapter()
      .stage(targetStage)
      .toFilter({ column, operator, values });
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

  const moveToNextInput = (editor: Editor) => {
    const caret = getCaretInput(editor);
    const next = caret ? caret.inputs[caret.index + 1] : undefined;
    return next ? editor.commands.setTextSelection(next.to) : false;
  };

  const advanceValues = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
    key: "," | "Tab",
  ) => {
    const draft = findDraftAt(editor.state.selection.$from);
    const step = draft ? getValueStep(draft) : null;
    if (!draft || !step) {
      return false;
    }
    const commit = () => commitDraft(context, editor, draft);
    const isTab = key === "Tab";
    const hasText = readDraft(draft).text.trim() !== "";
    return match(step.operator.valueKind)
      .with("multi", () =>
        isTab && !hasText
          ? commit()
          : setDraftValues(editor, draft, step.values),
      )
      .with("range", () => moveToNextInput(editor) || commit())
      .otherwise(() => isTab && commit());
  };

  const removeLastValue = (editor: Editor) => {
    const { selection } = editor.state;
    const draft = findDraftAt(selection.$from);
    const { valuesPart, step, text, values } = draft
      ? readDraft(draft)
      : { valuesPart: null, step: null, text: "", values: [] };
    const isAtInputStart =
      draft && selection.empty && selection.from === getInputRange(draft).from;
    if (!draft || !isAtInputStart || step !== "value" || !valuesPart) {
      return false;
    }
    if (text !== "") {
      return true;
    }
    return setDraftValues(editor, draft, values.slice(0, -1));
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
      insertDraft(editor, range, columnDraftContent(columnPart), targetStage);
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

  const onPickSuggestion = <F>(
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
        ({ operator }) =>
          draft && pickOperator(context, editor, draft, operator),
      )
      .with({ type: "boolOp" }, ({ boolOp }) =>
        insertBoolOp(
          { chain: () => editor.chain(), state: editor.state, range },
          boolOp,
        ),
      )
      .exhaustive();
  };

  const editPill = <F>(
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

  const editSelectedPill = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
  ) => {
    const { selection } = editor.state;
    const isPillSelected =
      selection instanceof NodeSelection && isPillNode(selection.node);
    return isPillSelected && editPill(context, editor, selection.from);
  };

  return {
    commitDraft,
    advanceValues,
    removeLastValue,
    onPickSuggestion,
    editPill,
    editSelectedPill,
  };
})();

export const {
  commitDraft,
  advanceValues,
  removeLastValue,
  onPickSuggestion,
  editPill,
  editSelectedPill,
} = draftActions;
