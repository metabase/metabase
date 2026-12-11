import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { createTestExtensions, pill, press } from "../../test-utils";
import { getTreeIndexAt, tokensToContent } from "../document";
import { isThenNode } from "../nodes/types";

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

const countThens = (editor: Editor) =>
  editor.state.doc.children.filter(isThenNode).length;

describe("trailing thens", () => {
  it("has no then for empty trees at the end", () => {
    const { editor } = setup({ tokensByTree: [[A], [], []] });
    expect(countThens(editor)).toBe(0);
  });

  it.each([{ tokensByTree: [[A], [B]] }, { tokensByTree: [[A], [], [B]] }])(
    "removes the thens of $tokensByTree with its last pill",
    ({ tokensByTree }) => {
      const { editor } = setup({ tokensByTree });
      editor.commands.setTextSelection(editor.state.doc.content.size);
      press(editor, "Backspace");
      expect(countThens(editor)).toBe(0);
      expect(
        getTreeIndexAt(editor.state.doc, editor.state.selection.from),
      ).toBe(0);
    },
  );
});
