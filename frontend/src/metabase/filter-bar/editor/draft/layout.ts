import type { Editor, Range } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { TextSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import type { PillToken } from "../../model";
import { getStageAt, insertAtStage } from "../document";
import {
  columnContent,
  draftNode,
  inputContent,
  operatorContent,
  rangeAndContent,
  valueContent,
} from "../nodes/nodes";
import {
  type DraftNode,
  isColumnNode,
  isOperatorNode,
  isValueNode,
} from "../nodes/types";

import { findDraftAt, getInputs, readDraft } from "./read";
import type {
  ColumnPart,
  DraftLayout,
  DraftParts,
  DraftPos,
  DraftStep,
  ValuesPart,
} from "./types";

const buildValuesPart = ({
  column,
  operator,
  values,
}: DraftParts): ValuesPart | null =>
  column && operator && values.length > 0
    ? {
        type: "values",
        parts: { column: column.column, operator: operator.operator, values },
        targetStage: column.targetStage,
      }
    : null;

const getCaretOffset = (nodes: readonly PmNode[], caretIndex: number) => {
  const before = nodes
    .slice(0, caretIndex)
    .reduce((size, node) => size + node.nodeSize, 0);
  return before + 1 + (nodes[caretIndex]?.content.size ?? 0);
};

const layoutDraft = (parts: DraftParts, step: DraftStep): DraftLayout => {
  const { values, column, operator } = parts;
  const valuesPart = parts.valuesPart ?? buildValuesPart(parts);
  const texts = values.map(String);

  const colContent = column ? [columnContent(column)] : [];
  const opContent = operator ? [operatorContent(operator)] : [];
  const valContent = valuesPart ? [valueContent(valuesPart)] : [];
  const colOpContent = [...colContent, ...opContent];
  return match(step)
    .with("column", () => ({
      content: [inputContent(column), ...opContent, ...valContent],
      caretIndex: 0,
    }))
    .with("operator", () => ({
      content: [...colContent, inputContent(operator), ...valContent],
      caretIndex: colContent.length,
    }))
    .with("value", () =>
      match(operator?.operator.valueKind)
        .with("single", () => ({
          content: [...colOpContent, inputContent(null, texts.at(-1) ?? "")],
          caretIndex: colOpContent.length,
        }))
        .with("range", () => {
          const [from = "", to = ""] = texts;
          return {
            content: [
              ...colOpContent,
              inputContent(null, from),
              rangeAndContent(),
              inputContent(null, to),
            ],
            caretIndex:
              from === "" ? colOpContent.length : colOpContent.length + 2,
          };
        })
        .otherwise(() => {
          const content = [...colOpContent, ...valContent, inputContent()];
          return { content, caretIndex: content.length - 1 };
        }),
    )
    .exhaustive();
};

const insertDraft = (
  editor: Editor,
  range: Range,
  node: DraftNode,
  targetStage: number,
): void => {
  const transaction = editor.state.tr;
  const pos = insertAtStage(transaction, range, node, targetStage);
  const inputs = getInputs({ node, pos });
  const caret = inputs.at(-1)?.to ?? pos + 1;
  editor.view.dispatch(
    transaction.setSelection(TextSelection.create(transaction.doc, caret)),
  );
};

export const insertDraftWithColumn = (
  editor: Editor,
  range: Range,
  column: ColumnPart,
): void =>
  insertDraft(
    editor,
    range,
    draftNode(editor.state.schema, [columnContent(column), inputContent()]),
    column.targetStage,
  );

export const insertDraftWithText = (
  editor: Editor,
  range: Range,
  text: string,
): void =>
  insertDraft(
    editor,
    range,
    draftNode(editor.state.schema, [inputContent(null, text)]),
    getStageAt(editor.state.doc, range.from),
  );

export const placeDraftInput = (
  editor: Editor,
  draft: DraftPos,
  parts: DraftParts,
  step: DraftStep,
) => {
  const { state } = editor;
  const { content, caretIndex } = layoutDraft(parts, step);
  const nodes = content.map((json) => state.schema.nodeFromJSON(json));
  const from = draft.pos + 1;
  const transaction = state.tr.replaceWith(
    from,
    draft.pos + draft.node.nodeSize - 1,
    nodes,
  );
  const caret = from + getCaretOffset(nodes, caretIndex);
  editor.view.dispatch(
    transaction.setSelection(TextSelection.create(transaction.doc, caret)),
  );
  return true;
};

export const insertPillDraft = <F>(
  editor: Editor,
  range: Range,
  pill: PillToken<F>,
  parts: DraftParts,
  step: DraftStep,
) => {
  const { state } = editor;
  const { content, caretIndex } = layoutDraft(parts, step);
  const node = draftNode(state.schema, content, pill);
  const transaction = state.tr.replaceRangeWith(range.from, range.to, node);
  const caret = range.from + 1 + getCaretOffset(node.children, caretIndex);
  editor.view.dispatch(
    transaction.setSelection(TextSelection.create(transaction.doc, caret)),
  );
  return true;
};

export const setDraftValues = (
  editor: Editor,
  draft: DraftPos,
  values: readonly unknown[],
) =>
  placeDraftInput(
    editor,
    draft,
    { ...readDraft(draft), values, valuesPart: null },
    "value",
  );

const getPartStep = (node: PmNode): DraftStep | null => {
  if (isColumnNode(node)) {
    return "column";
  }
  if (isOperatorNode(node)) {
    return "operator";
  }
  return isValueNode(node) ? "value" : null;
};

export const editClickedPart = (
  editor: Editor,
  node: PmNode,
  nodePos: number,
) => {
  const step = getPartStep(node);
  const draft = step
    ? findDraftAt(editor.state.doc.resolve(nodePos))
    : undefined;
  if (!step || !draft) {
    return false;
  }
  return placeDraftInput(editor, draft, readDraft(draft), step);
};

export const placeCaretInField = (editor: Editor, index: number) => {
  const draft = findDraftAt(editor.state.selection.$from);
  const input = draft ? getInputs(draft)[index] : undefined;
  return input ? editor.commands.setTextSelection(input.to) : false;
};
