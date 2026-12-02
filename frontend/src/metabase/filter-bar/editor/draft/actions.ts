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
  moveToNextInput,
  placeDraftInput,
  setDraftValues,
} from "./layout";
import {
  findDraftAt,
  findDraftStartingAt,
  getDraftRange,
  getInputRange,
  readDraft,
  readValues,
} from "./read";
import type { ColumnPart, Draft, DraftPick, DraftStep } from "./types";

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
  const getColumnPart = (draft: Draft | null) =>
    draft ? readDraft(draft).column : null;

  const getOperatorPart = (draft: Draft) => readDraft(draft).operator;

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

  const getValueStep = (draft: Draft) => {
    const columnPart = getColumnPart(draft);
    const operatorPart = getOperatorPart(draft);
    const { step, text } = readDraft(draft);
    if (!columnPart || !operatorPart || step !== "value") {
      return null;
    }
    const { operator } = operatorPart;
    const values = readValues(draft);
    return {
      column: columnPart.column,
      targetStage: columnPart.targetStage,
      operator,
      values:
        operator.valueKind === "multi" ? addListValues(values, text) : values,
    };
  };

  const commitValues = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
    draft: Draft,
    {
      column,
      targetStage,
      operator,
      values,
    }: NonNullable<ReturnType<typeof getValueStep>>,
  ) => {
    const hasValues = match(operator.valueKind)
      .with("none", () => true)
      .with(
        "range",
        () => values.length === 2 && values.every((value) => value !== ""),
      )
      .otherwise(() => values.length > 0);
    const filter = hasValues
      ? context
          .getAdapter()
          .stage(targetStage)
          .toFilter({ column, operator, values })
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

  const commitDraft = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
    draft: Draft,
  ) => {
    const step = getValueStep(draft);
    return step ? commitValues(context, editor, draft, step) : false;
  };

  const commitDraftAtCaret = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
  ) => {
    const draft = findDraftAt(editor.state.selection.$from);
    return draft ? commitDraft(context, editor, draft) : false;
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
    const commit = () => commitValues(context, editor, draft, step);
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
    const { valuesPart, step, text } = draft
      ? readDraft(draft)
      : { valuesPart: null, step: null, text: "" };
    const isAtInputStart =
      draft && selection.empty && selection.from === getInputRange(draft).from;
    if (!draft || !isAtInputStart || step !== "value" || !valuesPart) {
      return false;
    }
    if (text !== "") {
      return true;
    }
    const values = readValues(draft).slice(0, -1);
    return setDraftValues(editor, draft, values);
  };

  const pickColumn = <F>(
    { getAdapter, openExternalEditor }: ExtensionContext<F>,
    editor: Editor,
    range: Range,
    draft: Draft | null,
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
    const previous = getOperatorPart(draft)?.operator;
    const keepsOperator = operators
      .flat()
      .some(({ operator }) => operator === previous?.operator);
    placeDraftInput(
      editor,
      draft,
      {
        column: columnPart,
        operator: keepsOperator ? parts.operator : null,
        values: keepsOperator ? readValues(draft) : [],
      },
      keepsOperator ? "value" : "operator",
    );
  };

  const pickOperator = <F>(
    context: ExtensionContext<F>,
    editor: Editor,
    draft: Draft,
    operator: FilterOperator,
  ) => {
    const { column } = readDraft(draft);
    const previous = getOperatorPart(draft)?.operator;
    const keepsValues = previous?.valueKind === operator.valueKind;
    const values = keepsValues ? readValues(draft) : [];
    placeDraftInput(
      editor,
      draft,
      { column, operator: { type: "operator", operator }, values },
      "value",
    );
    if (operator.valueKind === "none") {
      commitDraftAtCaret(context, editor);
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
