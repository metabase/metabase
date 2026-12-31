import { fireEvent } from "@testing-library/react";
import { type Editor, findChildren } from "@tiptap/core";
import { TextSelection } from "@tiptap/pm/state";

import { delay } from "metabase/utils/promise";

import type { EditorContext } from "./editor/context";
import { documentToTokens } from "./editor/document";
import { insertPillDraft } from "./editor/draft/layout";
import { findDraftAt } from "./editor/draft/read";
import { createEditorExtensions } from "./editor/extensions";
import { isDraftNode } from "./editor/nodes/types";
import { POINTER_META } from "./editor/plugins/selection";
import {
  type PillToken,
  boolOpToken,
  closeToken,
  openToken,
  pillToken,
} from "./model";
import type {
  ColumnGroup,
  FilterBarAdapter,
  FilterBarTreeAdapter,
  FilterColumn,
  FilterOperator,
  FilterOperatorGroup,
  FilterParts,
  FilterTree,
  PillContent,
} from "./types";

export const createTestPill = (name: string): PillContent => ({
  type: "opaque",
  displayName: name,
  icon: "filter",
});

const createDefaultTestTreeAdapter = <F>(): FilterBarTreeAdapter<F> => ({
  columnGroups: () => [],
  operators: () => [],
  toFilter: () => null,
  toPill: (filter) => createTestPill(String(filter)),
  formatValues: () => "",
  isLockedFilter: () => false,
});

const createDefaultTestAdapter = <F>(): FilterBarAdapter<F> => {
  const treeAdapter = createDefaultTestTreeAdapter<F>();
  return {
    tree: () => treeAdapter,
  };
};

export const TEST_ADAPTER: FilterBarAdapter<string> =
  createDefaultTestAdapter();

const createTestContext = <F = string>(
  context: Partial<EditorContext<F>> = {},
): EditorContext<F> => {
  const defaultAdapter = createDefaultTestAdapter<F>();
  return {
    getAdapter: () => defaultAdapter,
    openExternalEditor: () => {},
    onSuggestionChange: () => {},
    onValuePickerChange: () => {},
    onPopoverKeyDown: () => false,
    ...context,
  };
};

export const createTestExtensions = <F = string>(
  context: Partial<EditorContext<F>> = {},
) =>
  createEditorExtensions<F>({
    caretClassName: "caret",
    promptClassName: "prompt",
    context: createTestContext(context),
  });

export const pill = (filter: string): PillToken<string> =>
  pillToken(filter, createTestPill(filter));

export const AND = boolOpToken("and");
export const OR = boolOpToken("or");
export const OPEN = openToken();
export const CLOSE = closeToken();

export const leaf = <F>(filter: F): FilterTree<F> => ({ type: "leaf", filter });

export const and = <F>(...children: FilterTree<F>[]): FilterTree<F> => ({
  type: "and",
  children,
});

export const or = <F>(...children: FilterTree<F>[]): FilterTree<F> => ({
  type: "or",
  children,
});

export type MockFilter =
  | { type: "column"; column: string; operator: string; values: string[] }
  | { type: "segment"; name: string }
  | { type: "expression"; expression: string };

const NUMBER_OPERATORS: FilterOperatorGroup[] = [
  [{ operator: "between", displayName: "is between", valueKind: "range" }],
  [
    { operator: "=", displayName: "is", symbol: "=", valueKind: "multi" },
    { operator: "!=", displayName: "is not", symbol: "≠", valueKind: "multi" },
  ],
  [
    {
      operator: ">",
      displayName: "greater than",
      symbol: ">",
      valueKind: "single",
    },
    {
      operator: ">=",
      displayName: "at least",
      symbol: "≥",
      valueKind: "single",
    },
    {
      operator: "<",
      displayName: "less than",
      symbol: "<",
      valueKind: "single",
    },
    {
      operator: "<=",
      displayName: "at most",
      symbol: "≤",
      valueKind: "single",
    },
  ],
  [{ operator: "is-empty", displayName: "is empty", valueKind: "none" }],
];

const TEXT_OPERATORS: FilterOperatorGroup[] = [
  [
    { operator: "=", displayName: "is", valueKind: "multi" },
    { operator: "!=", displayName: "is not", valueKind: "multi" },
  ],
  [{ operator: "contains", displayName: "contains", valueKind: "single" }],
  [{ operator: "is-empty", displayName: "is empty", valueKind: "none" }],
];

const DATE_OPERATORS: FilterOperatorGroup[] = [
  [
    {
      operator: "relative",
      displayName: "in",
      menuLabel: "Relative date range…",
      valueKind: "picker",
    },
  ],
];

type MockColumn = {
  column: FilterColumn;
  operators: FilterOperatorGroup[];
  treeIndex: number;
};

const MOCK_COLUMNS: MockColumn[] = [
  {
    column: { key: "id", value: "id", label: "ID", icon: "int" },
    operators: NUMBER_OPERATORS,
    treeIndex: 0,
  },
  {
    column: {
      key: "subtotal",
      value: "subtotal",
      label: "Subtotal",
      icon: "int",
    },
    operators: NUMBER_OPERATORS,
    treeIndex: 0,
  },
  {
    column: { key: "status", value: "status", label: "Status", icon: "string" },
    operators: TEXT_OPERATORS,
    treeIndex: 0,
  },
  {
    column: { key: "state", value: "state", label: "State", icon: "string" },
    operators: TEXT_OPERATORS,
    treeIndex: 0,
  },
  {
    column: {
      key: "created-at",
      value: "created-at",
      label: "Created At",
      icon: "calendar",
    },
    operators: DATE_OPERATORS,
    treeIndex: 0,
  },
  {
    column: { key: "count", value: "count", label: "Count", icon: "sum" },
    operators: NUMBER_OPERATORS,
    treeIndex: 1,
  },
];

const MOCK_SEGMENTS = ["Active users"];

const findColumn = (value: unknown) =>
  MOCK_COLUMNS.find(({ column }) => column.value === value);

const toMockPill = (filter: MockFilter): PillContent => {
  if (filter.type === "segment") {
    return { type: "opaque", displayName: filter.name, icon: "segment" };
  }
  if (filter.type === "expression") {
    return {
      type: "opaque",
      displayName: filter.expression,
      icon: "function",
      editor: "custom-expression",
    };
  }
  const mockColumn = findColumn(filter.column);
  const operator = mockColumn?.operators
    ?.flat()
    .find(({ operator }) => operator === filter.operator);
  if (!mockColumn || !operator) {
    return { type: "opaque", displayName: filter.column, icon: "filter" };
  }
  return {
    type: "parts",
    parts: { column: mockColumn.column, operator, values: filter.values },
  };
};

const formatMockValues = ({ values }: FilterParts): string =>
  values.map(String).join(", ");

const getMockColumnGroups = (treeIndex: number): ColumnGroup<MockFilter>[] => [
  {
    header: { label: "Orders", icon: "table" },
    sections: [
      {
        items:
          treeIndex === 0
            ? MOCK_SEGMENTS.map((name) => ({
                type: "filter",
                filter: { type: "segment", name },
                label: name,
                icon: "segment",
              }))
            : [],
      },
      {
        items: MOCK_COLUMNS.filter(
          (mockColumn) => mockColumn.treeIndex === treeIndex,
        ).map(({ column }) => ({ type: "column", column })),
      },
    ],
  },
  {
    header: { label: "Summaries", icon: "sum" },
    sections: [
      {
        items: MOCK_COLUMNS.filter(
          (mockColumn) => mockColumn.treeIndex === treeIndex + 1,
        ).map(({ column }) => ({
          type: "column",
          column,
          targetTree: treeIndex + 1,
        })),
      },
    ],
  },
];

export const MOCK_ADAPTER: FilterBarAdapter<MockFilter> = {
  tree: (treeIndex) => ({
    columnGroups: () => getMockColumnGroups(treeIndex),
    operators: (column) => findColumn(column.value)?.operators ?? [],
    toFilter: ({ column, operator, values }) => ({
      type: "column",
      column: String(column.value),
      operator: operator.operator,
      values: values.map(String),
    }),
    toPill: toMockPill,
    formatValues: formatMockValues,
    isLockedFilter: () => false,
  }),
};

export const mockFilter = (
  column: string,
  operator: string,
  ...values: string[]
): MockFilter => ({ type: "column", column, operator, values });

export const mockSegment = (name: string): MockFilter => ({
  type: "segment",
  name,
});

export const mockExpression = (expression: string): MockFilter => ({
  type: "expression",
  expression,
});

export type KeyModifiers = Pick<
  KeyboardEventInit,
  "shiftKey" | "metaKey" | "ctrlKey" | "altKey"
>;

export const getTokensByTree = <F = string>(editor: Editor) =>
  documentToTokens<F>(editor.state.doc);

export const press = (
  editor: Editor,
  key: string,
  modifiers: KeyModifiers = {},
) =>
  Boolean(
    editor.view.someProp("handleKeyDown", (handle) =>
      handle(editor.view, new KeyboardEvent("keydown", { key, ...modifiers })),
    ),
  );

export const type = (editor: Editor, text: string) => {
  [...text].forEach((char) => {
    const { from, to } = editor.state.selection;
    const isHandled = editor.view.someProp("handleTextInput", (handle) =>
      handle(editor.view, from, to, char, () => editor.state.tr),
    );
    if (!isHandled) {
      editor.view.dispatch(editor.state.tr.insertText(char, from, to));
    }
  });
};

/**
 * Types `text` with an IME, then waits for what runs after compositionend.
 * ProseMirror reads composed text through `handleTextInput`, as `type` does,
 * while `view.composing` is true.
 */
export const compose = async (editor: Editor, text: string) => {
  fireEvent.compositionStart(editor.view.dom);
  type(editor, text);
  fireEvent.compositionEnd(editor.view.dom);
  await delay(0);
};

/** Puts the caret at `pos`, which may leave a draft */
export const clickAt = (editor: Editor, pos: number) => {
  editor.view.dispatch(
    editor.state.tr
      .setSelection(TextSelection.create(editor.state.doc, pos))
      .setMeta(POINTER_META, true),
  );
};

/** Selects from `anchor` to `head` as a drag or Shift+arrows from a caret at `anchor` do */
export const selectText = (editor: Editor, anchor: number, head: number) => {
  editor.commands.setTextSelection(anchor);
  editor.view.dispatch(
    editor.state.tr.setSelection(
      TextSelection.create(editor.state.doc, anchor, head),
    ),
  );
};

export const findDraft = (editor: Editor) => {
  const [draft] = findChildren(editor.state.doc, isDraftNode);
  return draft ? { pos: draft.pos, text: draft.node.textContent } : null;
};

export const getCaretDraft = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (!draft) {
    throw new Error("Expected a draft at the caret");
  }
  return draft;
};

const EDIT_COLUMN: FilterColumn = {
  key: "c",
  value: "c",
  label: "C",
  icon: "int",
};
const EDIT_OPERATOR: FilterOperator = {
  operator: "=",
  displayName: "is",
  valueKind: "multi",
};

export const editPillAt = <F>(
  editor: Editor,
  pos: number,
  token: PillToken<F>,
  treeIndex = 0,
) =>
  insertPillDraft(
    editor,
    { from: pos, to: pos + 1 },
    token,
    {
      column: { type: "column", column: EDIT_COLUMN, targetTree: treeIndex },
      operator: { type: "operator", operator: EDIT_OPERATOR },
      values: [],
    },
    "value",
  );
