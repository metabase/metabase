import { Editor } from "@tiptap/core";
import { NodeSelection, TextSelection } from "@tiptap/pm/state";

import type { Token } from "../../model";
import {
  AND,
  OR,
  TEST_ADAPTER,
  clickAt,
  createTestExtensions,
  findDraft,
  getCaretDraft,
  getTokensByTree,
  pill,
  press,
  selectText,
  type,
} from "../../test-utils";
import type { FilterColumn, FilterOperator } from "../../types";
import { tokensToContent } from "../document";
import { draftNode, inputContent } from "../nodes/nodes";

import { handleNodeClick } from "./click";
import {
  insertDraftWithColumn,
  insertPillDraft,
  placeDraftInput,
} from "./layout";
import { findPartStep, getInputs, isTextDraft, readDraft } from "./read";
import type { ColumnPart, OperatorPart } from "./types";

const A = pill("A");
const B = pill("B");

const COLUMN: FilterColumn = { value: "c", label: "C", icon: "int" };
const LIST: FilterOperator = {
  operator: "=",
  displayName: "is",
  valueKind: "multi",
};
const BETWEEN: FilterOperator = {
  operator: "between",
  displayName: "is between",
  valueKind: "range",
};
const PICKER: FilterOperator = {
  operator: "specific",
  displayName: "is",
  valueKind: "picker",
};
const COLUMN_PART: ColumnPart = {
  type: "column",
  column: COLUMN,
  targetTree: 0,
};
const toOperatorPart = (operator: FilterOperator): OperatorPart => ({
  type: "operator",
  operator,
});

type SetupOpts = {
  tokensByTree: Token<string>[][];
};

const setup = ({ tokensByTree }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions({ getAdapter: () => TEST_ADAPTER }),
    content: tokensToContent(tokensByTree),
  });
  return { editor };
};

const createWithDraft = (
  tokens: Token<string>[],
  gap: number,
  text: string,
) => {
  const { editor } = setup({ tokensByTree: [tokens] });
  editor.commands.setTextSelection(gap);
  type(editor, text);
  return { editor };
};

const setupPillDraft = (operator: FilterOperator, values: unknown[]) => {
  const { editor } = setup({ tokensByTree: [[A]] });
  const operatorPart = toOperatorPart(operator);
  insertPillDraft(
    editor,
    { from: 1, to: 1 },
    pill("C"),
    { column: COLUMN_PART, operator: operatorPart, values },
    "value",
  );
  const read = () => {
    const draft = getCaretDraft(editor);
    return readDraft(draft);
  };
  const inputs = () => getInputs(getCaretDraft(editor));
  return { editor, operatorPart, read, inputs };
};

describe("draft", () => {
  describe("typing at the caret", () => {
    it("creates a draft with the typed text, the caret in it", () => {
      const { editor } = createWithDraft([A, AND, B], 2, "st");
      expect(findDraft(editor)).toEqual({ pos: 2, text: "st" });
      expect(editor.state.selection.from).toBe(6);
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });

    it("creates nothing for a space", () => {
      const { editor } = createWithDraft([A], 1, " ");
      expect(findDraft(editor)).toBeNull();
    });

    it("creates no draft for (", () => {
      const { editor } = createWithDraft([A], 1, "(");
      expect(findDraft(editor)).toBeNull();
    });
  });

  describe("text that becomes a bool op", () => {
    it.each([
      { text: "or ", boolOp: OR },
      { text: "OR ", boolOp: OR },
      { text: "And ", boolOp: AND },
    ])("turns $text into a bool op", ({ text, boolOp }) => {
      const { editor } = createWithDraft([A], 1, text);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A, boolOp]]);
      expect(editor.state.selection.from).toBe(2);
    });

    it.each([
      { text: "or ", boolOp: OR },
      { text: "and ", boolOp: AND },
    ])("puts $text in place of the bool op before it", ({ text, boolOp }) => {
      const { editor } = createWithDraft([A, AND, B], 2, text);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A, boolOp, B]]);
      expect(editor.state.selection.from).toBe(2);
    });

    it("keeps other text, even a word that ends with and / or", () => {
      const { editor } = createWithDraft([A], 1, "brand ");
      expect(findDraft(editor)?.text).toBe("brand ");
    });
  });

  describe("moving the caret", () => {
    it("moves the caret to the start of the draft on Home", () => {
      const { editor } = createWithDraft([A], 1, "st");
      press(editor, "Home");
      expect(findDraft(editor)?.text).toBe("st");
      expect(editor.state.selection.from).toBe(3);
    });

    it("moves the caret to the end of the draft on End", () => {
      const { editor } = createWithDraft([A], 1, "st");
      editor.commands.setTextSelection(3);
      press(editor, "End");
      expect(findDraft(editor)?.text).toBe("st");
      expect(editor.state.selection.from).toBe(5);
    });

    it("moves the caret to the start of its end of a range on Home", () => {
      const { editor, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      press(editor, "Home");
      expect(editor.state.selection.from).toBe(inputs()[1].from);
    });
  });

  describe("leaving", () => {
    it("removes the draft when a click takes the caret out of it", () => {
      const { editor } = createWithDraft([A, AND, B], 2, "x");
      clickAt(editor, 0);
      expect(findDraft(editor)).toBeNull();
    });

    // what ProseMirror reads from the DOM after a key moves the caret, such as
    // ArrowUp, Alt+ArrowLeft or Ctrl+A on macOS
    it.each([
      { name: "before", pos: 0, expected: 4 },
      { name: "after", pos: 8, expected: 5 },
    ])(
      "keeps a caret the keyboard moves $name the draft in its input",
      ({ pos, expected }) => {
        const { editor } = createWithDraft([A, AND, B], 2, "x");
        editor.commands.setTextSelection(pos);
        expect(findDraft(editor)).toMatchObject({ text: "x" });
        expect(editor.state.selection.from).toBe(expected);
      },
    );

    it("keeps a caret the keyboard moves onto the parts of a draft in its input", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      // C is between [20] and [100], with 3 between the column and the operator
      editor.commands.setTextSelection(3);
      expect(editor.state.selection.from).toBe(inputs()[1].from);
      expect(read()).toMatchObject({ texts: ["20", "100"] });
    });

    it.each([
      { key: "ArrowLeft", anchor: 6, head: 4 },
      { key: "ArrowRight", anchor: 4, head: 6 },
    ])(
      "lets the browser collapse a selection at the draft edge on $key",
      ({ key, anchor, head }) => {
        const { editor } = createWithDraft([A, AND, B], 2, "xy");
        selectText(editor, anchor, head);
        expect(press(editor, key)).toBe(false);
      },
    );

    it("keeps a new filter on ← from the operator to the column", () => {
      const { editor } = setup({ tokensByTree: [[]] });
      insertDraftWithColumn(editor, { from: 0, to: 0 }, COLUMN_PART);
      press(editor, "ArrowLeft");
      expect(readDraft(getCaretDraft(editor))).toMatchObject({
        step: "column",
        edited: COLUMN_PART,
      });
      press(editor, "ArrowLeft");
      expect(readDraft(getCaretDraft(editor))).toMatchObject({
        step: "column",
      });
    });

    it("lets the browser move the caret within the text", () => {
      const { editor } = createWithDraft([A, AND, B], 2, "x");
      expect(press(editor, "ArrowLeft", { shiftKey: true })).toBe(false);
      expect(press(editor, "ArrowLeft", { altKey: true })).toBe(false);
    });

    it("removes the draft on Escape", () => {
      const { editor } = createWithDraft([A], 1, "x");
      press(editor, "Escape");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A]]);
    });

    it("removes the draft once its text is gone", () => {
      const { editor } = createWithDraft([A], 1, "x");
      editor.commands.deleteRange({ from: 3, to: 4 });
      expect(findDraft(editor)).toBeNull();
    });
  });

  describe("selecting", () => {
    it.each([
      {
        name: "select all",
        select: (editor: Editor) => editor.commands.selectAll(),
        text: "x",
      },
      {
        // what ProseMirror reads from the DOM after Edit › Select All
        name: "the browser's select all",
        select: (editor: Editor) =>
          editor.view.dispatch(
            editor.state.tr.setSelection(
              TextSelection.create(
                editor.state.doc,
                0,
                editor.state.doc.content.size,
              ),
            ),
          ),
        text: "x",
      },
      {
        name: "a selection extended back",
        select: (editor: Editor) => selectText(editor, 5, 0),
        text: "xt",
      },
      {
        name: "a selection extended forward",
        select: (editor: Editor) => selectText(editor, 5, 9),
        text: "sx",
      },
    ])("cuts $name at the edges of the draft", ({ select, text }) => {
      const { editor } = createWithDraft([A, AND, B], 2, "st");
      select(editor);
      type(editor, "x");
      expect(findDraft(editor)).toMatchObject({ text });
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });

    it("selects only the end of a range with the caret on select all", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[1].from);
      editor.commands.selectAll();
      type(editor, "5");
      expect(read()).toMatchObject({ texts: ["20", "5"] });
    });

    // C is between [20] and [100], with the ends at 5–7 and 10–13
    it.each([
      { name: "back across the and", anchor: 13, head: 6, texts: ["20", "5"] },
      {
        name: "forward across the and",
        anchor: 5,
        head: 11,
        texts: ["5", "100"],
      },
      { name: "back over the parts", anchor: 7, head: 2, texts: ["5", "100"] },
    ])(
      "keeps a selection $name in the end of a range with the caret",
      ({ anchor, head, texts }) => {
        const { editor, operatorPart, read } = setupPillDraft(BETWEEN, [
          "20",
          "100",
        ]);
        selectText(editor, anchor, head);
        type(editor, "5");
        expect(read()).toMatchObject({
          column: COLUMN_PART,
          operator: operatorPart,
          texts,
        });
      },
    );

    it("keeps a new filter with no text on select all", () => {
      const { editor } = setup({ tokensByTree: [[]] });
      insertDraftWithColumn(editor, { from: 0, to: 0 }, COLUMN_PART);
      editor.commands.selectAll();
      expect(readDraft(getCaretDraft(editor))).toMatchObject({
        step: "operator",
        column: COLUMN_PART,
      });
    });

    it.each(["Backspace", "Delete"])(
      "empties the input of an edited part on %s after select all",
      (key) => {
        const { editor, read } = setupPillDraft(LIST, ["a", "b"]);
        press(editor, "ArrowLeft");
        press(editor, "ArrowLeft");
        type(editor, "xy");
        editor.commands.selectAll();
        press(editor, key);
        expect(read()).toMatchObject({
          step: "column",
          edited: COLUMN_PART,
          text: "",
          values: ["a", "b"],
        });
      },
    );

    it("leaves the draft when a pill is selected", () => {
      const { editor } = createWithDraft([A, AND, B], 2, "x");
      editor.commands.setNodeSelection(0);
      expect(findDraft(editor)).toBeNull();
      expect(editor.state.selection).toBeInstanceOf(NodeSelection);
    });
  });

  describe("isTextDraft", () => {
    // a pill being edited with typed text only: Backspace never gets here,
    // since an empty draft of a pill is removed with it
    const editAAsText = (editor: Editor) => {
      const draft = draftNode(
        editor.state.schema,
        [inputContent(null, "x")],
        A,
      );
      const transaction = editor.state.tr.replaceWith(0, 1, draft);
      editor.view.dispatch(
        transaction.setSelection(TextSelection.create(transaction.doc, 3)),
      );
    };

    it.each([
      {
        name: "typed text",
        create: () => createWithDraft([A], 1, "st").editor,
        expected: true,
      },
      {
        name: "a new filter with a column",
        create: () => {
          const { editor } = setup({ tokensByTree: [[]] });
          insertDraftWithColumn(editor, { from: 0, to: 0 }, COLUMN_PART);
          return editor;
        },
        expected: false,
      },
      {
        name: "the column of a new filter, edited after ←",
        create: () => {
          const { editor } = setup({ tokensByTree: [[]] });
          insertDraftWithColumn(editor, { from: 0, to: 0 }, COLUMN_PART);
          press(editor, "ArrowLeft");
          type(editor, "x");
          return editor;
        },
        expected: false,
      },
      {
        name: "a pill being edited",
        create: () => setupPillDraft(LIST, ["a"]).editor,
        expected: false,
      },
      {
        name: "a pill being edited, with typed text only",
        create: () => {
          const { editor } = setup({ tokensByTree: [[A]] });
          editAAsText(editor);
          return editor;
        },
        expected: false,
      },
    ])("is $expected for $name", ({ create, expected }) => {
      const editor = create();
      expect(isTextDraft(getCaretDraft(editor).node)).toBe(expected);
    });
  });

  describe("findPartStep", () => {
    it("matches an empty query at a bare caret", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      editor.commands.setTextSelection(2);
      expect(findPartStep(editor.state.selection.$from)).toEqual({
        range: { from: 2, to: 2 },
        query: "",
        text: "",
      });
    });

    it("matches the whole draft with its text as the query", () => {
      const { editor } = createWithDraft([A], 1, "st");
      expect(findPartStep(editor.state.selection.$from)).toMatchObject({
        range: { from: 1, to: 7 },
        query: "st",
      });
    });

    it("matches the operator step once the draft has a column", () => {
      const { editor } = setup({ tokensByTree: [[A]] });
      insertDraftWithColumn(editor, { from: 1, to: 1 }, COLUMN_PART);
      type(editor, "is");
      expect(findPartStep(editor.state.selection.$from)).toMatchObject({
        range: { from: 1, to: 8 },
        query: "is",
      });
    });

    it("does not match once the draft has an operator", () => {
      const { editor } = setup({ tokensByTree: [[A]] });
      insertDraftWithColumn(editor, { from: 1, to: 1 }, COLUMN_PART);
      placeDraftInput(
        editor,
        getCaretDraft(editor),
        { column: COLUMN_PART, operator: toOperatorPart(LIST), values: [] },
        "value",
      );
      expect(findPartStep(editor.state.selection.$from)).toBeNull();
    });

    it("matches the draft up to the input of the edited part", () => {
      const { editor } = setupPillDraft(LIST, ["a"]);
      press(editor, "ArrowLeft");
      expect(findPartStep(editor.state.selection.$from)).toEqual({
        range: { from: 1, to: 5 },
        query: "",
        text: "",
      });
    });
  });

  describe("column part", () => {
    it("replaces the draft text with the column, the caret after it", () => {
      const { editor } = createWithDraft([A], 1, "st");
      insertDraftWithColumn(editor, { from: 1, to: 7 }, COLUMN_PART);
      expect(findDraft(editor)).toEqual({ pos: 1, text: "" });
      expect(editor.state.selection.from).toBe(4);
    });

    it("keeps and / or as text after the column", () => {
      const { editor } = setup({ tokensByTree: [[A]] });
      insertDraftWithColumn(editor, { from: 1, to: 1 }, COLUMN_PART);
      type(editor, "or ");
      expect(findDraft(editor)?.text).toBe("or ");
    });

    it("removes the column on Backspace right after it", () => {
      const { editor } = setup({ tokensByTree: [[A]] });
      insertDraftWithColumn(editor, { from: 1, to: 1 }, COLUMN_PART);
      press(editor, "Backspace");
      expect(findDraft(editor)).toBeNull();
    });
  });

  describe("moving between parts", () => {
    it("edits the operator, then the column, on ArrowLeft", () => {
      const { editor, read, operatorPart } = setupPillDraft(LIST, ["a", "b"]);
      press(editor, "ArrowLeft");
      expect(read()).toMatchObject({
        step: "operator",
        edited: operatorPart,
        column: COLUMN_PART,
        values: ["a", "b"],
      });
      press(editor, "ArrowLeft");
      expect(read()).toMatchObject({ step: "column", edited: COLUMN_PART });
    });

    it("goes back to the values on ArrowRight", () => {
      const { editor, read } = setupPillDraft(LIST, ["a", "b"]);
      press(editor, "ArrowLeft");
      press(editor, "ArrowLeft");
      press(editor, "ArrowRight");
      expect(read()).toMatchObject({ step: "operator" });
      press(editor, "ArrowRight");
      expect(read()).toMatchObject({
        step: "value",
        edited: null,
        values: ["a", "b"],
      });
    });

    it("removes the edited operator and its values on Backspace", () => {
      const { editor, read } = setupPillDraft(LIST, ["a", "b"]);
      press(editor, "ArrowLeft");
      press(editor, "Backspace");
      expect(read()).toMatchObject({
        step: "operator",
        edited: null,
        column: COLUMN_PART,
        operator: null,
        values: [],
      });
    });

    it("edits a part on click", () => {
      const { editor, read } = setupPillDraft(LIST, ["a"]);
      const draft = getCaretDraft(editor);
      handleNodeClick(
        editor,
        draft.node.child(0),
        draft.pos + 1,
        new MouseEvent("click"),
      );
      expect(read()).toMatchObject({ step: "column", edited: COLUMN_PART });
    });

    it("puts the edited part back on Escape", () => {
      const { editor, read, operatorPart } = setupPillDraft(LIST, ["a", "b"]);
      press(editor, "ArrowLeft");
      press(editor, "Escape");
      expect(read()).toMatchObject({
        step: "value",
        edited: null,
        operator: operatorPart,
        values: ["a", "b"],
      });
    });

    it("edits a single value in place", () => {
      const { read } = setupPillDraft(
        { operator: ">", displayName: "greater than", valueKind: "single" },
        ["10"],
      );
      expect(read()).toMatchObject({
        step: "value",
        valuesPart: null,
        texts: ["10"],
        values: ["10"],
      });
    });

    it("edits both ends of a range in place", () => {
      const { read } = setupPillDraft(BETWEEN, ["20", "100"]);
      expect(read()).toMatchObject({
        step: "value",
        texts: ["20", "100"],
        values: ["20", "100"],
      });
    });

    it("keeps an empty start of a range in its place", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["", "100"]);
      expect(read()).toMatchObject({ texts: ["", "100"], values: ["", "100"] });
      expect(editor.state.selection.from).toBe(inputs()[0].from);
    });

    it("moves between the ends of a range with the arrows", () => {
      const { editor, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[1].from);
      press(editor, "ArrowLeft");
      expect(editor.state.selection.from).toBe(inputs()[0].to);
      press(editor, "ArrowRight");
      expect(editor.state.selection.from).toBe(inputs()[1].from);
    });

    it("keeps the range values when it edits the operator", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[0].from);
      press(editor, "ArrowLeft");
      expect(read()).toMatchObject({
        step: "operator",
        values: ["20", "100"],
      });
      press(editor, "Escape");
      expect(read()).toMatchObject({ step: "value", texts: ["20", "100"] });
    });

    it("goes from the start of a range to its end on Tab", () => {
      const { editor, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[0].from);
      press(editor, "Tab");
      expect(editor.state.selection.from).toBe(inputs()[1].to);
    });

    it("edits the part before on Shift+Tab", () => {
      const { editor, read } = setupPillDraft(BETWEEN, ["20", "100"]);
      press(editor, "Tab", { shiftKey: true });
      press(editor, "Tab", { shiftKey: true });
      expect(read()).toMatchObject({
        step: "operator",
        values: ["20", "100"],
      });
    });

    it("goes back to the values on Tab from the operator", () => {
      const { editor, read } = setupPillDraft(LIST, ["a"]);
      press(editor, "ArrowLeft");
      press(editor, "Tab");
      expect(read()).toMatchObject({ step: "value", values: ["a"] });
    });

    it("goes to the first end on Backspace at the start of the second", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[1].from);
      press(editor, "Backspace");
      expect(editor.state.selection.from).toBe(inputs()[0].to);
      expect(read()).toMatchObject({ texts: ["20", "100"] });
    });

    it("keeps the and of a range on Delete at the end of its start", () => {
      const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
      editor.commands.setTextSelection(inputs()[0].to);
      expect(press(editor, "Delete")).toBe(true);
      expect(read()).toMatchObject({ texts: ["20", "100"] });
    });

    it("adds no value node to a list with no values", () => {
      const { read } = setupPillDraft(LIST, []);
      expect(read()).toMatchObject({ step: "value", valuesPart: null });
    });
  });

  describe("placeholders", () => {
    const getPlaceholders = (editor: Editor) =>
      [...editor.view.dom.querySelectorAll("[data-placeholder]")].map(
        (element) => element.getAttribute("data-placeholder"),
      );

    it.each([
      { name: "the edited column", keys: 2, expected: ["C"] },
      { name: "the edited operator", keys: 1, expected: ["is"] },
    ])("shows the label of $name", ({ keys, expected }) => {
      const { editor } = setupPillDraft(LIST, ["a"]);
      Array.from({ length: keys }).forEach(() => press(editor, "ArrowLeft"));
      expect(getPlaceholders(editor)).toEqual(expected);
    });

    it.each([
      { operator: BETWEEN, values: [], expected: ["Min", "Max"] },
      { operator: LIST, values: [], expected: ["Value"] },
      { operator: LIST, values: ["a"], expected: ["Add more"] },
      { operator: PICKER, values: [], expected: ["…"] },
      { operator: PICKER, values: ["a"], expected: [] },
    ])(
      "shows $expected for $operator.operator with $values",
      ({ operator, values, expected }) => {
        const { editor } = setupPillDraft(operator, values);
        expect(getPlaceholders(editor)).toEqual(expected);
      },
    );
  });

  describe("editing a pill", () => {
    const editA = () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      insertPillDraft(
        editor,
        { from: 0, to: 1 },
        A,
        { column: COLUMN_PART, operator: toOperatorPart(LIST), values: [] },
        "value",
      );
      return { editor };
    };

    it("keeps the pill in the trees while it is edited", () => {
      const { editor } = editA();
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });

    // TEST_ADAPTER makes no filters, so no draft here can be committed
    it("puts the pill back when the caret leaves a draft that is not a valid filter", () => {
      const { editor } = editA();
      clickAt(editor, editor.state.doc.content.size);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });

    it("removes the pill when its draft is erased", () => {
      const { editor } = editA();
      press(editor, "Backspace");
      press(editor, "Backspace");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[AND, B]]);
    });

    it("puts the pill back on Escape, even when changed", () => {
      const { editor } = editA();
      type(editor, "x");
      press(editor, "Escape");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });
  });
});
