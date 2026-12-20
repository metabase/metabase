import { Editor } from "@tiptap/core";

import type { Token } from "../model";
import { createTestExtensions, getTokensByTree, pill } from "../test-utils";

import { placePill, tokensToContent } from "./document";

const A = pill("A");
const B = pill("B");
const C = pill("C");

type SetupOpts = {
  tokensByTree: Token<string>[][];
};

const setup = ({ tokensByTree }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent(tokensByTree),
  });
  const placeC = (from: number, treeIndex: number, to = from) =>
    placePill(editor, { from, to }, C, treeIndex);
  return { editor, placeC };
};

describe("placePill", () => {
  it("puts a pill of the caret tree at the caret", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A, B]] });
    placeC(1, 0);
    expect(getTokensByTree(editor)).toEqual([[A, C, B]]);
    expect(editor.state.selection.from).toBe(2);
  });

  it("replaces the range with the pill", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A, B]] });
    placeC(0, 0, 1);
    expect(getTokensByTree(editor)).toEqual([[C, B]]);
    expect(editor.state.selection.from).toBe(1);
  });

  it("puts a pill of a later tree at the end of that tree", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A], [B]] });
    placeC(0, 1);
    expect(getTokensByTree(editor)).toEqual([[A], [B, C]]);
  });

  it("puts a pill of an earlier tree before the next then", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A], [B]] });
    placeC(3, 0);
    expect(getTokensByTree(editor)).toEqual([[A, C], [B]]);
    expect(editor.state.selection.from).toBe(4);
  });

  it("adds the missing then before a pill of a new tree", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A]] });
    placeC(0, 1);
    expect(getTokensByTree(editor)).toEqual([[A], [C]]);
  });

  it("adds every missing then before a pill of a far tree", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A]] });
    placeC(0, 2);
    expect(getTokensByTree(editor)).toEqual([[A], [], [C]]);
  });

  it("keeps the caret at the end of its tree when the pill goes to a later tree", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A], [B]] });
    placeC(0, 1);
    expect(getTokensByTree(editor)).toEqual([[A], [B, C]]);
    expect(editor.state.selection.from).toBe(1);
  });

  it("keeps the caret in its tree when the pill goes to a new tree", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A]] });
    placeC(1, 1);
    expect(getTokensByTree(editor)).toEqual([[A], [C]]);
    expect(editor.state.selection.from).toBe(1);
  });

  it("keeps the caret in a middle tree when the pill goes to the tree after it", () => {
    const { editor, placeC } = setup({ tokensByTree: [[A], [B]] });
    placeC(3, 2);
    expect(getTokensByTree(editor)).toEqual([[A], [B], [C]]);
    expect(editor.state.selection.from).toBe(3);
  });
});
