import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { OR, createTestExtensions, pill } from "../../test-utils";
import { tokensToContent } from "../document";

const A = pill("A");
const B = pill("B");

type SetupOpts = {
  stages: Token<string>[][];
};

const setup = ({ stages }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent(stages),
  });
  return { editor };
};

const findCaretIndex = (dom: HTMLElement) =>
  [...dom.children].findIndex((child) => child.matches(".caret"));

describe("caret", () => {
  it("is drawn at the caret position", () => {
    const { editor } = setup({ stages: [[A, OR, B]] });
    editor.commands.setTextSelection(2);
    expect(findCaretIndex(editor.view.dom)).toBe(2);
  });

  it("is not drawn when a pill is selected", () => {
    const { editor } = setup({ stages: [[A, OR, B]] });
    editor.commands.setNodeSelection(0);
    expect(editor.view.dom.querySelector(".caret")).toBeNull();
  });
});
