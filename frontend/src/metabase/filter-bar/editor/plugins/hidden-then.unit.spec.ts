import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { createTestExtensions, editPillAt, pill } from "../../test-utils";
import { tokensToContent } from "../document";
import { insertDraftWithText } from "../draft/layout";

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

const countHidden = (editor: Editor) =>
  editor.view.dom.querySelectorAll("[data-hidden]").length;

const getHiddenCount = (...tokensByTree: Token<string>[][]) =>
  countHidden(setup({ tokensByTree }).editor);

describe("hidden then", () => {
  it.each([
    { tokensByTree: [[], [A]], hidden: 1 },
    { tokensByTree: [[], [], [A]], hidden: 2 },
  ])(
    "hides every then with no row filters before it in $tokensByTree",
    ({ tokensByTree, hidden }) => {
      expect(getHiddenCount(...tokensByTree)).toBe(hidden);
    },
  );

  it("shows a then after a row filter", () => {
    expect(getHiddenCount([A], [B])).toBe(0);
  });

  it("hides the then of an empty tree", () => {
    expect(getHiddenCount([A], [], [B])).toBe(1);
  });

  it("hides the then of an empty last tree", () => {
    expect(getHiddenCount([A], [])).toBe(1);
  });

  it("shows a then after a row filter that is being edited", () => {
    const { editor } = setup({ tokensByTree: [[A], [B]] });
    editPillAt(editor, 0, A);
    expect(countHidden(editor)).toBe(0);
  });

  it("shows the then of a tree with only a draft in it", () => {
    const { editor } = setup({ tokensByTree: [[A], []] });
    insertDraftWithText(editor, { from: 2, to: 2 }, "co");
    expect(countHidden(editor)).toBe(0);
  });
});
