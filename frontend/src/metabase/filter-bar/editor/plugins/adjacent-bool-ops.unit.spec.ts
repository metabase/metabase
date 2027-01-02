import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import {
  AND,
  CLOSE,
  OPEN,
  OR,
  createTestExtensions,
  getTokensByTree,
  pill,
  press,
} from "../../test-utils";
import { tokensToContent } from "../document";

const A = pill("A");
const B = pill("B");
const C = pill("C");
const D = pill("D");

type SetupOpts = {
  tokensByTree: Token<string>[][];
};

const setup = ({ tokensByTree }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent(tokensByTree),
  });
  return { editor };
};

const removeNodeAt = (editor: Editor, pos: number) => {
  const node = editor.state.doc.nodeAt(pos);
  if (node) {
    editor.view.dispatch(editor.state.tr.delete(pos, pos + node.nodeSize));
  }
};

describe("adjacent bool ops", () => {
  it.each([
    { name: "or", tokens: [A, OR, B, OR, C], expected: [A, OR, C] },
    { name: "and", tokens: [A, AND, B, AND, C], expected: [A, AND, C] },
    { name: "and before", tokens: [A, AND, B, OR, C], expected: [A, OR, C] },
    { name: "and after", tokens: [A, OR, B, AND, C], expected: [A, OR, C] },
  ])(
    "keeps one connector when the pill between $name is removed",
    ({ tokens, expected }) => {
      const { editor } = setup({ tokensByTree: [tokens] });
      removeNodeAt(editor, 2);
      expect(getTokensByTree(editor)).toEqual([expected]);
    },
  );

  it("keeps one connector when a selected pill is removed", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B, OR, C]] });
    editor.commands.setNodeSelection(2);
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual([[A, OR, C]]);
  });

  it("keeps the caret where the pill was", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B, OR, C]] });
    editor.commands.setTextSelection(3);
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual([[A, OR, C]]);
    expect(editor.state.selection.from).toBe(1);
  });

  it("keeps one connector when several pills are removed", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B, AND, C, OR, D]] });
    editor.commands.setTextSelection({ from: 2, to: 5 });
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual([[A, OR, D]]);
  });

  it("keeps connectors that a parenthesis parts", () => {
    const { editor } = setup({
      tokensByTree: [[OPEN, A, OR, B, CLOSE, OR, C]],
    });
    removeNodeAt(editor, 3);
    expect(getTokensByTree(editor)).toEqual([[OPEN, A, OR, CLOSE, OR, C]]);
  });
});
