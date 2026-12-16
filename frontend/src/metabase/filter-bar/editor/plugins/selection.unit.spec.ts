import { Editor } from "@tiptap/core";
import { TextSelection } from "@tiptap/pm/state";

import type { Token } from "../../model";
import {
  AND,
  createTestExtensions,
  findDraft,
  getTokensByTree,
  pill,
  press,
  type,
} from "../../test-utils";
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

const selectText = (editor: Editor, anchor: number, head: number) => {
  editor.commands.setTextSelection(anchor);
  editor.view.dispatch(
    editor.state.tr.setSelection(
      TextSelection.create(editor.state.doc, anchor, head),
    ),
  );
};

describe("selection bounds", () => {
  // A then B, with A at 0–1, then at 1–2 and B at 2–3
  it.each([
    {
      name: "forward from the first tree",
      select: (editor: Editor) => selectText(editor, 0, 3),
      expected: [[], [B]],
    },
    {
      name: "back from the last tree",
      select: (editor: Editor) => selectText(editor, 3, 0),
      expected: [[A]],
    },
    {
      name: "of select all",
      select: (editor: Editor) => {
        editor.commands.setTextSelection(3);
        editor.commands.selectAll();
      },
      expected: [[A]],
    },
  ])("keeps a selection $name in its tree", ({ select, expected }) => {
    const { editor } = setup({ tokensByTree: [[A], [B]] });
    select(editor);
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual(expected);
  });

  it("keeps the thens of an empty tree", () => {
    const { editor } = setup({ tokensByTree: [[A], [], [B]] });
    selectText(editor, 0, editor.state.doc.content.size);
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual([[], [], [B]]);
  });

  it("types over a selection only in its tree", () => {
    const { editor } = setup({ tokensByTree: [[A], [B]] });
    selectText(editor, 0, 3);
    type(editor, "x");
    expect(findDraft(editor)).toMatchObject({ pos: 0, text: "x" });
    expect(getTokensByTree(editor)).toEqual([[], [B]]);
  });

  it("selects everything on select all with one tree", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    editor.commands.selectAll();
    press(editor, "Backspace");
    expect(getTokensByTree(editor)).toEqual([[]]);
  });
});
