import type { Editor, JSONContent, Range } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { TextSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import type { PillToken } from "../../model";
import { getTreeIndexAt, insertAtTree } from "../document";
import {
  columnContent,
  draftNode,
  inputContent,
  operatorContent,
  rangeAndContent,
  valueContent,
} from "../nodes/nodes";

import { findDraftAt, getDefaultStep, getInputs, readDraft } from "./read";
import {
  type ColumnPart,
  type DraftLayout,
  type DraftParts,
  type DraftPos,
  type DraftStep,
  type ValuesPart,
  isDraftStep,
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
        targetTree: column.targetTree,
      }
    : null;

const getCaretOffset = (nodes: readonly PmNode[], caretIndex: number) => {
  const before = nodes
    .slice(0, caretIndex)
    .reduce((size, node) => size + node.nodeSize, 0);
  return before + 1 + (nodes[caretIndex]?.content.size ?? 0);
};

const layoutDraft = (
  parts: DraftParts,
  step: DraftStep | null,
): DraftLayout => {
  const valuesPart = parts.valuesPart ?? buildValuesPart(parts);
  const texts = parts.values.map(String);

  const column = parts.column ? [columnContent(parts.column)] : [];
  const operator = parts.operator ? [operatorContent(parts.operator)] : [];
  const listContent = valuesPart ? [valueContent(valuesPart)] : [];
  const fixed = [...column, ...operator];
  return match(step ?? getDefaultStep(parts))
    .with("column", () => ({
      content: [inputContent(parts.column), ...operator, ...listContent],
      caretIndex: 0,
    }))
    .with("operator", () => ({
      content: [...column, inputContent(parts.operator), ...listContent],
      caretIndex: column.length,
    }))
    .with("value", () =>
      match(parts.operator?.operator.valueKind)
        .with("single", () => ({
          content: [...fixed, inputContent(null, texts.at(-1) ?? "")],
          caretIndex: fixed.length,
        }))
        .with("range", () => {
          const [from = "", to = ""] = texts;
          return {
            content: [
              ...fixed,
              inputContent(null, from),
              rangeAndContent(),
              inputContent(null, to),
            ],
            caretIndex: from === "" ? fixed.length : fixed.length + 2,
          };
        })
        .otherwise(() => {
          const content = [...fixed, ...listContent, inputContent()];
          return { content, caretIndex: content.length - 1 };
        }),
    )
    .exhaustive();
};

const insertDraft = (
  editor: Editor,
  range: Range,
  draftContent: JSONContent[],
  targetTree: number,
): void => {
  const node = draftNode(editor.state.schema, draftContent);
  const transaction = editor.state.tr;
  const pos = insertAtTree(transaction, range, node, targetTree);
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
    [columnContent(column), inputContent()],
    column.targetTree,
  );

export const insertDraftWithText = (
  editor: Editor,
  range: Range,
  text: string,
): void =>
  insertDraft(
    editor,
    range,
    [inputContent(null, text)],
    getTreeIndexAt(editor.state.doc, range.from),
  );

export const placeDraftInput = (
  editor: Editor,
  draft: DraftPos,
  parts: DraftParts,
  step: DraftStep | null,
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
  step: DraftStep | null,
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

export const editClickedPart = (
  editor: Editor,
  node: PmNode,
  nodePos: number,
) => {
  const step = isDraftStep(node.type.name) ? node.type.name : null;
  const draft = findDraftAt(editor.state.doc.resolve(nodePos));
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
