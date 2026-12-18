import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { OR, createTestExtensions, pill } from "../../test-utils";
import { tokensToContent } from "../document";

const A = pill("A");
const B = pill("B");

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

const findCaretIndex = (dom: HTMLElement) =>
  [...dom.children].findIndex((child) => child.matches(".caret"));

describe("caret", () => {
  it("is drawn at the caret position", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    editor.commands.setTextSelection(2);
    expect(findCaretIndex(editor.view.dom)).toBe(2);
  });

  it("is not drawn when a pill is selected", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    editor.commands.setNodeSelection(0);
    expect(editor.view.dom.querySelector(".caret")).toBeNull();
  });

  it("is not drawn when everything is selected", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    editor.commands.selectAll();
    expect(editor.view.dom.querySelector(".caret")).toBeNull();
  });

  it("is drawn when everything is selected in an empty bar", () => {
    const { editor } = setup({ tokensByTree: [[]] });
    editor.commands.selectAll();
    expect(editor.view.dom.querySelector(".caret")).not.toBeNull();
  });
});
