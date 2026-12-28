import { Editor } from "@tiptap/core";

import { fireEvent } from "__support__/ui";

import type { Token } from "../../model";
import {
  OR,
  createTestExtensions,
  findDraft,
  getCaretDraft,
  getTokensByTree,
  pill,
  selectText,
  type,
} from "../../test-utils";
import { tokensToContent } from "../document";
import { getInputs } from "../draft/read";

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

const cut = (editor: Editor) =>
  fireEvent.cut(editor.view.dom, {
    clipboardData: { clearData: () => {}, setData: () => {} },
  });

describe("no cut", () => {
  it("keeps a selected pill on Cut", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    editor.commands.setNodeSelection(0);
    expect(cut(editor)).toBe(false);
    expect(getTokensByTree(editor)).toEqual([[A, OR, B]]);
  });

  it("keeps pills and connectors in a text selection on Cut", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    selectText(editor, 0, 3);
    expect(cut(editor)).toBe(false);
    expect(getTokensByTree(editor)).toEqual([[A, OR, B]]);
  });

  it("cuts selected text within a draft input", () => {
    const { editor } = setup({ tokensByTree: [[A]] });
    editor.commands.setTextSelection(1);
    type(editor, "abc");
    const [input] = getInputs(getCaretDraft(editor));
    selectText(editor, input.from + 1, input.to);
    cut(editor);
    expect(findDraft(editor)?.text).toBe("a");
  });
});
