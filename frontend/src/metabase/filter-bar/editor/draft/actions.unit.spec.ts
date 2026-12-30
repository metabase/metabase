import { Editor } from "@tiptap/core";

import { checkNotNull } from "metabase/utils/types";

import { type Token, boolOpToken, isPillToken, pillToken } from "../../model";
import {
  MOCK_ADAPTER,
  type MockFilter,
  clickAt,
  createTestExtensions,
  findDraft,
  getCaretDraft,
  getTokensByTree,
  mockExpression,
  mockFilter,
  mockSegment,
  press,
  type,
} from "../../test-utils";
import type {
  FilterBarAdapter,
  FilterColumn,
  FilterOperator,
} from "../../types";
import { tokensToContent } from "../document";

import {
  commitDraft,
  editPill,
  pickColumn,
  pickExternalEditor,
  pickOperator,
} from "./actions";
import { setDraftValues } from "./layout";
import { findPartStep, getDraftRange, getInputRange, readDraft } from "./read";
import type { DraftStep } from "./types";

const ID: FilterColumn = { key: "id", value: "id", label: "ID", icon: "int" };
const SUBTOTAL: FilterColumn = {
  key: "subtotal",
  value: "subtotal",
  label: "Subtotal",
  icon: "int",
};
const COUNT: FilterColumn = {
  key: "count",
  value: "count",
  label: "Count",
  icon: "sum",
};
const STATUS: FilterColumn = {
  key: "status",
  value: "status",
  label: "Status",
  icon: "string",
};
const TIME: FilterColumn = {
  key: "time",
  value: "time",
  label: "Time",
  icon: "clock",
  editor: "filter-picker",
};

const IS: FilterOperator = {
  operator: "=",
  displayName: "is",
  valueKind: "multi",
};
const IS_NOT: FilterOperator = {
  operator: "!=",
  displayName: "is not",
  valueKind: "multi",
};
const GREATER: FilterOperator = {
  operator: ">",
  displayName: "greater than",
  valueKind: "single",
};
const BETWEEN: FilterOperator = {
  operator: "between",
  displayName: "is between",
  valueKind: "range",
};
const IS_EMPTY: FilterOperator = {
  operator: "is-empty",
  displayName: "is empty",
  valueKind: "none",
};
const RELATIVE: FilterOperator = {
  operator: "relative",
  displayName: "in",
  valueKind: "picker",
};
const SPECIFIC: FilterOperator = {
  operator: "specific",
  displayName: "is",
  valueKind: "picker",
};

const mockPill = (filter: MockFilter) =>
  pillToken(filter, MOCK_ADAPTER.tree(0).toPill(filter));

const getFirstFilter = (editor: Editor) => {
  const [[token]] = getTokensByTree<MockFilter>(editor);
  return isPillToken(token) ? token.filter : null;
};

const START = { from: 0, to: 0 };

type SetupOpts = {
  tokensByTree?: Token<MockFilter>[][];
  adapter?: FilterBarAdapter<MockFilter>;
};

const setupEditor = ({
  tokensByTree = [],
  adapter = MOCK_ADAPTER,
}: SetupOpts = {}) => {
  const openExternalEditor = jest.fn();
  const editor = new Editor({
    extensions: createTestExtensions<MockFilter>({
      getAdapter: () => adapter,
      openExternalEditor,
    }),
    content: tokensToContent(tokensByTree),
  });
  return { editor, openExternalEditor };
};

const setup = (
  column: FilterColumn,
  operator: FilterOperator,
  adapter?: FilterBarAdapter<MockFilter>,
) => {
  const testEditor = setupEditor({ adapter });
  const { editor } = testEditor;
  pickColumn(editor, START, column, 0);
  pickOperator(editor, START, operator);
  const read = () => {
    const draft = getCaretDraft(editor);
    return readDraft(draft);
  };
  return { ...testEditor, read };
};

const setupPill = (filter: MockFilter) => {
  const testEditor = setupEditor({ tokensByTree: [[mockPill(filter)]] });
  const read = () => {
    const draft = getCaretDraft(testEditor.editor);
    return readDraft(draft);
  };
  return { ...testEditor, read };
};

describe("draft actions", () => {
  // the rest of leaving a draft is in draft.unit.spec.ts; these need an
  // adapter that makes filters
  describe("leaving the draft", () => {
    it.each<{
      change: string;
      edit: (editor: Editor) => void;
      expected: MockFilter;
    }>([
      {
        change: "value",
        edit: (editor) => {
          editPill(editor, 0);
          type(editor, "2");
        },
        expected: mockFilter("subtotal", "=", "1", "2"),
      },
      {
        change: "operator",
        edit: (editor) => {
          editPill(editor, 0, "operator");
          pickOperator(editor, START, IS_NOT);
        },
        expected: mockFilter("subtotal", "!=", "1"),
      },
      {
        change: "column",
        edit: (editor) => {
          editPill(editor, 0, "column");
          pickColumn(editor, START, ID, 0);
          pickOperator(editor, START, IS);
          type(editor, "1");
        },
        expected: mockFilter("id", "=", "1"),
      },
    ])("commits a pill with a changed $change", ({ edit, expected }) => {
      const { editor } = setupPill(mockFilter("subtotal", "=", "1"));
      edit(editor);
      clickAt(editor, 0);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[mockPill(expected)]]);
    });

    it("commits a new filter", () => {
      const { editor } = setup(SUBTOTAL, GREATER);
      type(editor, "10");
      clickAt(editor, 0);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", ">", "10"))],
      ]);
    });

    it.each(["10", 10])(
      "keeps the filter of an unchanged pill with the value %p",
      (value) => {
        const filter = mockFilter("subtotal", ">", "10");
        const pill = pillToken(filter, {
          type: "parts",
          parts: { column: SUBTOTAL, operator: GREATER, values: [value] },
        });
        const { editor } = setupEditor({ tokensByTree: [[pill]] });
        editPill(editor, 0);
        clickAt(editor, 0);
        expect(findDraft(editor)).toBeNull();
        expect(getFirstFilter(editor)).toBe(filter);
      },
    );
  });

  describe("commitDraft", () => {
    it("commits a range with an empty end", () => {
      const { editor } = setup(SUBTOTAL, BETWEEN);
      type(editor, "10");
      press(editor, "Enter");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "between", "10", ""))],
      ]);
    });

    it("commits a range with an empty start", () => {
      const { editor, read } = setup(SUBTOTAL, BETWEEN);
      press(editor, ",");
      type(editor, "20");
      expect(read()).toMatchObject({ texts: ["", "20"] });
      press(editor, "Enter");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "between", "", "20"))],
      ]);
    });

    it("does not commit a range with both ends empty", () => {
      const { editor } = setup(SUBTOTAL, BETWEEN);
      press(editor, "Enter");
      expect(findDraft(editor)).not.toBeNull();
      expect(getTokensByTree(editor)).toEqual([[]]);
    });

    it("keeps the filter of an unchanged pill on Enter", () => {
      const filter = mockFilter("status", "=", "paid", "shipped");
      const { editor } = setupPill(filter);
      editPill(editor, 0);
      expect(press(editor, "Enter")).toBe(true);
      expect(findDraft(editor)).toBeNull();
      expect(getFirstFilter(editor)).toBe(filter);
    });

    it("commits a filter with no values at its operator step", () => {
      const filter = mockFilter("status", "is-empty");
      const { editor, read } = setupPill(filter);
      editPill(editor, 0);
      expect(read()).toMatchObject({ step: "operator" });
      expect(commitDraft(editor, getCaretDraft(editor))).toBe(true);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[mockPill(filter)]]);
    });

    it("keeps the draft when the adapter makes no filter", () => {
      const adapter: FilterBarAdapter<MockFilter> = {
        tree: (treeIndex) => ({
          ...MOCK_ADAPTER.tree(treeIndex),
          toFilter: () => null,
        }),
      };
      const { editor } = setup(SUBTOTAL, GREATER, adapter);
      type(editor, "5");
      press(editor, "Enter");
      expect(findDraft(editor)).not.toBeNull();
      expect(getTokensByTree(editor)).toEqual([[]]);
    });

    it("adds the typed text to the list values", () => {
      const { editor } = setup(SUBTOTAL, IS);
      type(editor, "1");
      press(editor, ",");
      type(editor, "2");
      press(editor, "Enter");
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "=", "1", "2"))],
      ]);
    });

    it("adds the typed list to the values, skipping empty and repeated ones", () => {
      const { editor } = setup(SUBTOTAL, IS);
      setDraftValues(editor, getCaretDraft(editor), [1]);
      type(editor, "1, 2,, 2");
      press(editor, "Enter");
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "=", "1", "2"))],
      ]);
    });
  });

  describe("advanceValues on ,", () => {
    it("turns the typed text into a list value on ,", () => {
      const { editor, read } = setup(SUBTOTAL, IS);
      type(editor, "1");
      expect(press(editor, ",")).toBe(true);
      expect(read()).toMatchObject({ text: "", values: ["1"] });
    });

    it("goes to the end of a range on , and then commits it", () => {
      const { editor, read } = setup(SUBTOTAL, BETWEEN);
      type(editor, "10");
      press(editor, ",");
      type(editor, "20");
      expect(read()).toMatchObject({ texts: ["10", "20"] });
      press(editor, ",");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "between", "10", "20"))],
      ]);
    });

    it("leaves , in a single value to others", () => {
      const { editor } = setup(SUBTOTAL, GREATER);
      type(editor, "5");
      expect(press(editor, ",")).toBe(false);
    });
  });

  describe("advanceValues on Tab", () => {
    it("turns the typed text into a list value on Tab", () => {
      const { editor, read } = setup(SUBTOTAL, IS);
      type(editor, "1");
      press(editor, "Tab");
      expect(findDraft(editor)).not.toBeNull();
      expect(read()).toMatchObject({ text: "", values: ["1"] });
    });

    it("commits a list with no typed text on Tab", () => {
      const { editor } = setup(SUBTOTAL, IS);
      type(editor, "1");
      press(editor, "Tab");
      press(editor, "Tab");
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "=", "1"))],
      ]);
    });

    it("commits a range on Tab at its last input", () => {
      const { editor } = setup(SUBTOTAL, BETWEEN);
      type(editor, "10");
      press(editor, "Tab");
      type(editor, "20");
      press(editor, "Tab");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", "between", "10", "20"))],
      ]);
    });

    it("commits a single value on Tab", () => {
      const { editor } = setup(SUBTOTAL, GREATER);
      type(editor, "5");
      press(editor, "Tab");
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("subtotal", ">", "5"))],
      ]);
    });
  });

  describe("removeLastValue", () => {
    const setupList = () => {
      const testEditor = setup(SUBTOTAL, IS);
      type(testEditor.editor, "1");
      press(testEditor.editor, ",");
      type(testEditor.editor, "2");
      press(testEditor.editor, ",");
      return testEditor;
    };

    it("removes the last value on Backspace at the input start", () => {
      const { editor, read } = setupList();
      expect(press(editor, "Backspace")).toBe(true);
      expect(read()).toMatchObject({ values: ["1"] });
    });

    it("keeps the values on Backspace at the start of typed text", () => {
      const { editor, read } = setupList();
      type(editor, "x");
      editor.commands.setTextSelection(
        getInputRange(getCaretDraft(editor)).from,
      );
      expect(press(editor, "Backspace")).toBe(true);
      expect(read()).toMatchObject({ text: "x", values: ["1", "2"] });
    });

    it("leaves Backspace after typed text to others", () => {
      const { editor, read } = setupList();
      type(editor, "x");
      expect(press(editor, "Backspace")).toBe(false);
      expect(read()).toMatchObject({ text: "x", values: ["1", "2"] });
    });
  });

  describe("pick column", () => {
    const TIME_EDITOR_REQUEST = {
      editor: "filter-picker",
      column: TIME,
      pos: 0,
      targetTree: 0,
    };

    const getCaretStepRange = (editor: Editor) =>
      checkNotNull(findPartStep(editor.state.selection.$from)).range;

    it.each([
      {
        name: "has the operator",
        filter: mockFilter("subtotal", "=", "1", "2"),
        column: ID,
      },
      {
        name: "does not have the operator",
        filter: mockFilter("subtotal", "between", "1", "2"),
        column: STATUS,
      },
      {
        name: "has the operator without values",
        filter: mockFilter("status", "is-empty"),
        column: SUBTOTAL,
      },
    ])(
      "resets the operator and values when the new column $name",
      ({ filter, column }) => {
        const { editor, read } = setupPill(filter);
        editPill(editor, 0, "column");
        pickColumn(editor, START, column, 0);
        expect(read()).toMatchObject({
          step: "operator",
          edited: null,
          column: { column },
          operator: null,
          values: [],
        });
      },
    );

    it("puts the old pill back on Escape after a new column is picked", () => {
      const filter = mockFilter("subtotal", "=", "1");
      const { editor } = setupPill(filter);
      editPill(editor, 0, "column");
      pickColumn(editor, START, ID, 0);
      press(editor, "Escape");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[mockPill(filter)]]);
    });

    it("opens the column's external editor in place of the typed draft", () => {
      const { editor, openExternalEditor } = setupEditor();
      type(editor, "Ti");
      pickColumn(editor, getCaretStepRange(editor), TIME, 0);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[]]);
      expect(openExternalEditor).toHaveBeenCalledTimes(1);
      expect(openExternalEditor).toHaveBeenCalledWith(
        editor,
        TIME_EDITOR_REQUEST,
      );
    });

    it("keeps the edited pill while the new column's external editor is open", () => {
      const filter = mockFilter("subtotal", "=", "1");
      const { editor, openExternalEditor } = setupPill(filter);
      editPill(editor, 0, "column");
      pickColumn(editor, getCaretStepRange(editor), TIME, 0);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[mockPill(filter)]]);
      expect(openExternalEditor).toHaveBeenCalledTimes(1);
      expect(openExternalEditor).toHaveBeenCalledWith(
        editor,
        TIME_EDITOR_REQUEST,
      );
    });
  });

  describe("operator with no values", () => {
    const filter = mockFilter("status", "is-empty");

    it("goes from the column back to the operator on Escape", () => {
      const { editor, read } = setupPill(filter);
      editPill(editor, 0, "column");
      press(editor, "Escape");
      expect(read()).toMatchObject({
        step: "operator",
        edited: { type: "operator", operator: IS_EMPTY },
      });
    });

    it("puts the pill back on Escape at the operator", () => {
      const { editor } = setupPill(filter);
      editPill(editor, 0, "operator");
      press(editor, "Escape");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[mockPill(filter)]]);
    });

    it("stays at the operator on ArrowRight", () => {
      const { editor, read } = setupPill(filter);
      editPill(editor, 0, "operator");
      press(editor, "ArrowRight");
      expect(read()).toMatchObject({ step: "operator" });
    });
  });

  describe("column of a later tree", () => {
    const ROW_FILTER = mockFilter("id", ">", "1");
    const COUNT_FILTER = mockFilter("count", ">", "5");
    const AFTER_ROW_PILL = { from: 1, to: 1 };

    const setupLaterTreeDraft = () => {
      const testEditor = setupEditor({
        tokensByTree: [[mockPill(ROW_FILTER)]],
      });
      const { editor } = testEditor;
      pickColumn(editor, AFTER_ROW_PILL, COUNT, 1);
      pickOperator(editor, AFTER_ROW_PILL, GREATER);
      type(editor, "5");
      return testEditor;
    };

    it("keeps the draft in the caret tree", () => {
      const { editor } = setupEditor({
        tokensByTree: [[mockPill(ROW_FILTER)]],
      });
      pickColumn(editor, AFTER_ROW_PILL, COUNT, 1);
      expect(findDraft(editor)).toEqual({ pos: 1, text: "" });
      expect(getTokensByTree(editor)).toEqual([[mockPill(ROW_FILTER)]]);
    });

    it("puts the pill into its tree and keeps the caret in the caret tree", () => {
      const { editor } = setupLaterTreeDraft();
      commitDraft(editor, getCaretDraft(editor));
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(ROW_FILTER)],
        [mockPill(COUNT_FILTER)],
      ]);
      expect(editor.state.selection.from).toBe(1);
    });

    it("keeps the caret in the caret tree after the filter was applied with the draft open", () => {
      const { editor } = setupLaterTreeDraft();
      commitDraft(editor, getCaretDraft(editor), true);
      expect(findDraft(editor)?.pos).toBe(2);
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(ROW_FILTER)],
        [mockPill(COUNT_FILTER)],
      ]);

      commitDraft(editor, getCaretDraft(editor), true);
      commitDraft(editor, getCaretDraft(editor));

      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(ROW_FILTER)],
        [mockPill(COUNT_FILTER)],
      ]);
      expect(editor.state.selection.from).toBe(1);
    });

    it("keeps the caret after an edited pill of a later tree", () => {
      const { editor } = setupEditor({
        tokensByTree: [
          [mockPill(ROW_FILTER)],
          [mockPill(mockFilter("count", "=", "5"))],
        ],
      });
      editPill(editor, 2);
      type(editor, "6");
      commitDraft(editor, getCaretDraft(editor));
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(ROW_FILTER)],
        [mockPill(mockFilter("count", "=", "5", "6"))],
      ]);
      expect(editor.state.selection.from).toBe(3);
    });
  });

  describe("pick external editor", () => {
    it("opens the editor of a later tree column where the draft was", () => {
      const { editor, openExternalEditor } = setupEditor({
        tokensByTree: [[mockPill(mockFilter("id", ">", "1"))]],
      });
      pickColumn(editor, { from: 1, to: 1 }, COUNT, 1);
      const range = getDraftRange(getCaretDraft(editor));
      pickExternalEditor(editor, range, {
        editor: "custom-expression",
        targetTree: 1,
      });
      expect(editor.state.doc.content.size).toBe(1);
      expect(openExternalEditor).toHaveBeenCalledWith(editor, {
        editor: "custom-expression",
        pos: 1,
        targetTree: 1,
      });
    });

    it("edits the pill whose column list it was picked from", () => {
      const filter = mockFilter("subtotal", "=", "1");
      const { editor, openExternalEditor } = setupPill(filter);
      editPill(editor, 0, "column");
      pickExternalEditor(
        editor,
        checkNotNull(findPartStep(editor.state.selection.$from)).range,
        { editor: "custom-expression", targetTree: 0 },
        { editsDraftPill: true },
      );
      expect(getTokensByTree(editor)).toEqual([[mockPill(filter)]]);
      expect(openExternalEditor).toHaveBeenCalledWith(editor, {
        editor: "custom-expression",
        filter,
        pos: 0,
        targetTree: 0,
      });
    });
  });

  describe("pick operator", () => {
    it.each([
      { operator: IS_NOT, values: ["1", "2"] },
      { operator: GREATER, values: [] },
    ])("keeps $values for $operator.operator", ({ operator, values }) => {
      const { editor, read } = setupPill(mockFilter("subtotal", "=", "1", "2"));
      editPill(editor, 0, "operator");
      pickOperator(editor, START, operator);
      expect(read()).toMatchObject({ step: "value", values });
    });

    it.each([
      { operator: RELATIVE, values: ["previous 3 days"] },
      { operator: SPECIFIC, values: [] },
    ])(
      "keeps picked values only for the same picker operator: $values for $operator.operator",
      ({ operator, values }) => {
        const { editor, read } = setupPill(
          mockFilter("created-at", "relative", "previous 3 days"),
        );
        editPill(editor, 0, "operator");
        pickOperator(editor, START, operator);
        expect(read()).toMatchObject({ step: "value", values });
      },
    );

    it("commits an operator with no values right away", () => {
      const { editor } = setup(STATUS, IS_EMPTY);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([
        [mockPill(mockFilter("status", "is-empty"))],
      ]);
    });
  });

  describe("editPill", () => {
    it("does not edit a pill with no parts and no editor", () => {
      const { editor, openExternalEditor } = setupPill(
        mockSegment("Active users"),
      );
      expect(editPill(editor, 0)).toBe(false);
      expect(findDraft(editor)).toBeNull();
      expect(openExternalEditor).not.toHaveBeenCalled();
    });

    it("opens the editor of a pill with no parts", () => {
      const filter = mockExpression("[Total] > 10");
      const { editor, openExternalEditor } = setupPill(filter);
      expect(editPill(editor, 0)).toBe(true);
      expect(findDraft(editor)).toBeNull();
      expect(openExternalEditor).toHaveBeenCalledWith(editor, {
        editor: "custom-expression",
        filter,
        pos: 0,
        targetTree: 0,
      });
    });

    it.each<DraftStep>(["column", "operator", "value"])(
      "edits the %s step",
      (step) => {
        const { editor, read } = setupPill(mockFilter("subtotal", "=", "1"));
        editPill(editor, 0, step);
        expect(read()).toMatchObject({ step });
      },
    );
  });

  describe("editSelectedPill", () => {
    it.each([
      {
        filter: mockFilter("subtotal", "=", "1"),
        expected: { step: "value", values: ["1"] },
      },
      {
        filter: mockFilter("status", "is-empty"),
        expected: { step: "operator", edited: { operator: IS_EMPTY } },
      },
    ])(
      "edits a selected $filter.operator pill at its last step on Enter",
      ({ filter, expected }) => {
        const { editor, read } = setupPill(filter);
        editor.commands.setNodeSelection(0);
        expect(press(editor, "Enter")).toBe(true);
        expect(read()).toMatchObject(expected);
      },
    );

    it.each<{
      name: string;
      select: (editor: Editor) => void;
    }>([
      {
        name: "a caret",
        select: (editor) => editor.commands.setTextSelection(0),
      },
      {
        name: "a selected bool op",
        select: (editor) => editor.commands.setNodeSelection(1),
      },
    ])("does nothing on ArrowDown with $name", ({ select }) => {
      const { editor } = setupEditor({
        tokensByTree: [
          [mockPill(mockFilter("id", ">", "1")), boolOpToken("or")],
        ],
      });
      select(editor);
      expect(press(editor, "ArrowDown")).toBe(false);
      expect(findDraft(editor)).toBeNull();
    });
  });
});
