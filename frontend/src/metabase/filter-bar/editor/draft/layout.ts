import type { Editor, JSONContent, Range } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { TextSelection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import type { PillToken } from "../../model";
import { getOriginTreeIndex, getTreeIndexAt, placeNode } from "../document";
import {
  columnContent,
  draftNode,
  inputContent,
  operatorContent,
  rangeAndContent,
  valueContent,
} from "../nodes/nodes";

import { getDefaultStep, readDraft } from "./read";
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
        targetTree: column.targetTree,
      }
    : null;

const getCaretOffset = (nodes: readonly PmNode[], caretIndex: number) => {
  const before = nodes
    .slice(0, caretIndex)
    .reduce((size, node) => size + node.nodeSize, 0);
  return before + 1 + (nodes[caretIndex]?.content.size ?? 0);
};

const caretAtEnd = (content: JSONContent[]): DraftLayout => ({
  content,
  caretIndex: content.length - 1,
});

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
        .with("single", () =>
          caretAtEnd([...fixed, inputContent(null, texts.at(-1) ?? "")]),
        )
        .with("range", () => {
          const [from = "", to = ""] = texts;
          const isFirstInput =
            parts.inputIndex === undefined
              ? from === ""
              : parts.inputIndex === 0;
          return {
            content: [
              ...fixed,
              inputContent(null, from),
              rangeAndContent(),
              inputContent(null, to),
            ],
            caretIndex: isFirstInput ? fixed.length : fixed.length + 2,
          };
        })
        .otherwise(() =>
          caretAtEnd([...fixed, ...listContent, inputContent()]),
        ),
    )
    .exhaustive();
};

const insertDraft = <F>(
  editor: Editor,
  range: Range,
  { content, caretIndex }: DraftLayout,
  draftTreeIndex: number,
  pill: PillToken<F> | null = null,
) => {
  const { doc, schema } = editor.state;
  const node = draftNode(schema, content, pill, getOriginTreeIndex(doc, range));
  return placeNode(
    editor,
    range,
    node,
    draftTreeIndex,
    1 + getCaretOffset(node.children, caretIndex),
  );
};

export const insertDraftWithColumn = (
  editor: Editor,
  range: Range,
  column: ColumnPart,
) =>
  insertDraft(
    editor,
    range,
    caretAtEnd([columnContent(column), inputContent()]),
    getTreeIndexAt(editor.state.doc, range.from),
  );

export const insertDraftWithText = (
  editor: Editor,
  range: Range,
  text: string,
) =>
  insertDraft(
    editor,
    range,
    caretAtEnd([inputContent(null, text)]),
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
  parts: DraftParts & { column: ColumnPart },
  step: DraftStep | null,
) =>
  insertDraft(
    editor,
    range,
    layoutDraft(parts, step),
    parts.column.targetTree,
    pill,
  );

export const setDraftValues = (
  editor: Editor,
  draft: DraftPos,
  values: readonly unknown[],
  inputIndex?: number,
) =>
  placeDraftInput(
    editor,
    draft,
    { ...readDraft(draft), values, valuesPart: null, inputIndex },
    "value",
  );
