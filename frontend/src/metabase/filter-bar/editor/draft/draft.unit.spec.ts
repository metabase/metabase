import { Editor } from "@tiptap/core";
import { NodeSelection, TextSelection } from "@tiptap/pm/state";

import { fireEvent } from "__support__/ui";
import { delay } from "metabase/utils/promise";

import { type Token, openToken } from "../../model";
import {
  AND,
  OR,
  TEST_ADAPTER,
  clickAt,
  compose,
  createTestExtensions,
  findDraft,
  getCaretDraft,
  getTokensByTree,
  pill,
  press,
  selectText,
  type,
} from "../../test-utils";
import type {
  FilterBarAdapter,
  FilterColumn,
  FilterOperator,
} from "../../types";
import { tokensToContent } from "../document";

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

const COLUMN: FilterColumn = { key: "c", value: "c", label: "C", icon: "int" };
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
  adapter?: FilterBarAdapter<string>;
};

const setup = ({ tokensByTree, adapter = TEST_ADAPTER }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions({ getAdapter: () => adapter }),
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

const setupColumnDraft = () => {
  const { editor } = setup({ tokensByTree: [[A]] });
  insertDraftWithColumn(editor, { from: 1, to: 1 }, COLUMN_PART);
  const read = () => readDraft(getCaretDraft(editor));
  return { editor, read };
};

const setupPillDraft = (
  operator: FilterOperator,
  values: unknown[],
  adapter?: FilterBarAdapter<string>,
) => {
  const { editor } = setup({ tokensByTree: [[A]], adapter });
  const operatorPart = toOperatorPart(operator);
  insertPillDraft(
    editor,
    { from: 1, to: 1 },
    pill("C"),
    { column: COLUMN_PART, operator: operatorPart, values },
    "value",
  );
  const read = () => readDraft(getCaretDraft(editor));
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

    it("keeps a selected pill when a space is typed", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      editor.commands.setNodeSelection(2);
      type(editor, " ");
      expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    });

    it("creates no draft for (", () => {
      const { editor } = createWithDraft([A], 1, "(");
      expect(findDraft(editor)).toBeNull();
    });
  });

  describe("composing with an IME", () => {
    const setupComposing = (tokensByTree: Token<string>[][], gap: number) => {
      const { editor } = setup({ tokensByTree });
      editor.commands.setTextSelection(gap);
      return { editor, dom: editor.view.dom };
    };

    it("keeps composed text out of a draft until the composition ends", async () => {
      const { editor, dom } = setupComposing([[A]], 1);
      fireEvent.compositionStart(dom);
      type(editor, "かん");
      expect(findDraft(editor)).toBeNull();

      fireEvent.compositionEnd(dom);
      await delay(0);
      expect(findDraft(editor)).toEqual({ pos: 1, text: "かん" });
    });

    it("waits for the last of chained compositions", async () => {
      const { editor, dom } = setupComposing([[]], 0);
      fireEvent.compositionStart(dom);
      type(editor, "가");
      fireEvent.compositionEnd(dom);
      fireEvent.compositionStart(dom);
      await delay(0);
      expect(findDraft(editor)).toBeNull();

      type(editor, "나");
      fireEvent.compositionEnd(dom);
      await delay(0);
      expect(findDraft(editor)).toEqual({ pos: 0, text: "가나" });
    });

    it.each([
      { name: "an empty bar", tokensByTree: [[]], gap: 0, pos: 0 },
      { name: "pills", tokensByTree: [[A, AND, B]], gap: 2, pos: 2 },
      { name: "a later tree", tokensByTree: [[A], [B]], gap: 2, pos: 2 },
    ])(
      "puts composed text in a draft at the caret in $name",
      async ({ tokensByTree, gap, pos }) => {
        const { editor } = setupComposing(tokensByTree, gap);
        await compose(editor, "é");
        expect(findDraft(editor)).toEqual({ pos, text: "é" });
        const [input] = getInputs(getCaretDraft(editor));
        expect(editor.state.selection.head).toBe(input.to);
        expect(getTokensByTree(editor)).toEqual(tokensByTree);
      },
    );

    it("leaves nothing behind after composing only whitespace", async () => {
      const { editor } = setupComposing([[A]], 1);
      await compose(editor, "　");
      expect(editor.getText()).toBe("");
      expect(findDraft(editor)).toBeNull();
    });

    it("composes into a draft that is already there", async () => {
      const { editor } = setupComposing([[A]], 1);
      type(editor, "s");
      await compose(editor, "かん");
      expect(findDraft(editor)).toEqual({ pos: 1, text: "sかん" });
    });

    it("turns a composed paren into a connector, not a draft", async () => {
      const { editor } = setupComposing([[A]], 0);
      await compose(editor, "(");
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)[0]).toContainEqual(openToken());
    });
  });

  describe("pasting", () => {
    it("pastes text like it was typed", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      editor.commands.setTextSelection(2);
      fireEvent.paste(editor.view.dom, {
        clipboardData: { getData: () => "sta" },
      });
      expect(findDraft(editor)).toEqual({ pos: 2, text: "sta" });
    });

    it("pastes into a draft that is already there", () => {
      const { editor } = createWithDraft([A], 1, "s");
      fireEvent.paste(editor.view.dom, {
        clipboardData: { getData: () => "ta" },
      });
      expect(findDraft(editor)).toEqual({ pos: 1, text: "sta" });
    });

    const pastePlainText = (editor: Editor, text: string) =>
      fireEvent.paste(editor.view.dom, {
        clipboardData: {
          getData: (format: string) => (format === "text/plain" ? text : ""),
        },
      });

    it("turns pasted lines into list values", () => {
      const { editor, read, inputs } = setupPillDraft(LIST, []);
      pastePlainText(editor, "Widget\r\n Gizmo \n\nGadget\n");
      expect(read()).toMatchObject({
        values: ["Widget", "Gizmo", "Gadget"],
        texts: [""],
      });
      expect(editor.state.selection.from).toBe(inputs()[0].to);
    });

    it("turns pasted tab-separated cells into list values", () => {
      const { editor, read } = setupPillDraft(LIST, []);
      pastePlainText(editor, "a\tb\tc\nd\te");
      expect(read().values).toEqual(["a", "b", "c", "d", "e"]);
    });

    it("keeps a pasted line with a comma as one list value", () => {
      const { editor, read } = setupPillDraft(LIST, []);
      pastePlainText(editor, "foo\nHope, Bob");
      expect(read().values).toEqual(["foo", "Hope, Bob"]);
    });

    it.each([
      ["1, 2, 3\n", "1, 2, 3"],
      ['"Hope, Bob"\n', '"Hope, Bob"'],
    ])("pastes a single line %j as text", (text, expected) => {
      const { editor, read } = setupPillDraft(LIST, []);
      pastePlainText(editor, text);
      expect(read()).toMatchObject({ values: [], texts: [expected] });
    });

    it.each([
      ['"Hope, Bob"\n"Widget"', ["Hope, Bob", "Widget"]],
      ["Widget,\nGizmo,", ["Widget", "Gizmo"]],
      ['"Hope, Bob",\nWidget', ["Hope, Bob", "Widget"]],
      ['5" pipe\nWidget', ['5" pipe', "Widget"]],
      ["1,234\n5,678", ["1,234", "5,678"]],
    ])("reads pasted lines %j as list values", (text, values) => {
      const { editor, read } = setupPillDraft(LIST, []);
      pastePlainText(editor, text);
      expect(read().values).toEqual(values);
    });

    describe("with an adapter that converts pasted values", () => {
      const adapter: FilterBarAdapter<string> = {
        tree: (index) => ({
          ...TEST_ADAPTER.tree(index),
          parsePastedValues: (_column, texts) =>
            texts.map((text) => (text === "1,234" ? "1234" : text)),
        }),
      };

      it("converts pasted lines", () => {
        const { editor, read } = setupPillDraft(LIST, ["1234"], adapter);
        pastePlainText(editor, "1,234\n5678");
        expect(read().values).toEqual(["1234", "5678"]);
      });

      it.each([
        ["1,234", "1234"],
        ["1,234\n", "1234"],
        ["1, 2, 3", "1, 2, 3"],
      ])("pastes a single line %j as the text %j", (text, expected) => {
        const { editor, read } = setupPillDraft(LIST, [], adapter);
        pastePlainText(editor, text);
        expect(read()).toMatchObject({ values: [], texts: [expected] });
      });
    });

    it("adds pasted lines after the list values, without repeats", () => {
      const { editor, read } = setupPillDraft(LIST, ["Widget"]);
      pastePlainText(editor, "Gizmo\nWidget\nGizmo");
      expect(read().values).toEqual(["Widget", "Gizmo"]);
    });

    it("turns the text typed around the selection into list values too", () => {
      const { editor, read, inputs } = setupPillDraft(LIST, []);
      type(editor, "foo, bar");
      const [input] = inputs();
      editor.commands.setTextSelection({
        from: input.from + 3,
        to: input.from + 5,
      });
      pastePlainText(editor, "Hope, Bob\nAnn");
      expect(read()).toMatchObject({
        values: ["foo", "Hope, Bob", "Ann", "bar"],
        texts: [""],
      });
    });

    it("pastes lines into a range input as comma-separated text", () => {
      const { editor, read } = setupPillDraft(BETWEEN, []);
      pastePlainText(editor, "1\t2\n3");
      expect(read().texts[0]).toBe("1, 2, 3");
    });

    it("pastes lines into the text of a draft with no parts yet", () => {
      const { editor } = createWithDraft([A], 1, "s");
      pastePlainText(editor, "a\nb");
      expect(findDraft(editor)).toEqual({ pos: 1, text: "sa, b" });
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
      const { editor, read } = setupColumnDraft();
      press(editor, "ArrowLeft");
      expect(read()).toMatchObject({ step: "column", edited: COLUMN_PART });
      press(editor, "ArrowLeft");
      expect(read()).toMatchObject({ step: "column" });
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
      const { editor, read } = setupColumnDraft();
      editor.commands.selectAll();
      expect(read()).toMatchObject({ step: "operator", column: COLUMN_PART });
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
    const isText = (editor: Editor) => isTextDraft(getCaretDraft(editor).node);

    it("is true for typed text", () => {
      const { editor } = createWithDraft([A], 1, "st");
      expect(isText(editor)).toBe(true);
    });

    it("is false once a column is picked, even while it is edited", () => {
      const { editor } = setupColumnDraft();
      expect(isText(editor)).toBe(false);
      press(editor, "ArrowLeft");
      type(editor, "x");
      expect(isText(editor)).toBe(false);
    });

    it("is false for a pill being edited, even with only typed text left", () => {
      const { editor, read, inputs } = setupPillDraft(LIST, []);
      expect(isText(editor)).toBe(false);
      press(editor, "Backspace");
      type(editor, "x");
      editor.commands.setTextSelection(inputs()[0].from);
      press(editor, "Backspace");
      expect(read()).toMatchObject({ column: null, operator: null, text: "x" });
      expect(isText(editor)).toBe(false);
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
      const { editor } = setupColumnDraft();
      type(editor, "is");
      expect(findPartStep(editor.state.selection.$from)).toMatchObject({
        range: { from: 1, to: 8 },
        query: "is",
      });
    });

    it("does not match once the draft has an operator", () => {
      const { editor } = setupColumnDraft();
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
      const { editor } = setupColumnDraft();
      type(editor, "or ");
      expect(findDraft(editor)?.text).toBe("or ");
    });

    it("removes the column on Backspace right after it", () => {
      const { editor } = setupColumnDraft();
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

    it.each(["ArrowRight", "Tab"])(
      "goes from the operator to the start of a range on %s",
      (key) => {
        const { editor, read, inputs } = setupPillDraft(BETWEEN, ["20", "100"]);
        editor.commands.setTextSelection(inputs()[0].from);
        press(editor, "ArrowLeft");
        press(editor, key);
        expect(read()).toMatchObject({ step: "value", texts: ["20", "100"] });
        expect(editor.state.selection.from).toBe(inputs()[0].to);
      },
    );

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
