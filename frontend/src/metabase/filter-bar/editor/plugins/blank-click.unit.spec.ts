import { Editor } from "@tiptap/core";

import {
  AND,
  TEST_ADAPTER,
  createTestExtensions,
  editPillAt,
  findDraft,
  getCaretDraft,
  getTokensByTree,
  pill,
} from "../../test-utils";
import { tokensToContent } from "../document";

const A = pill("A");
const B = pill("B");

/** Edits the last pill; `clickAt` clicks the bar where `posAtCoords` resolves to `pos` */
const setup = () => {
  const editor = new Editor({
    extensions: createTestExtensions({ getAdapter: () => TEST_ADAPTER }),
    content: tokensToContent([[A, AND, B]]),
  });
  editPillAt(editor, 2, B);
  const draft = getCaretDraft(editor);
  const clickAt = (pos: number) => {
    jest.spyOn(editor.view, "posAtCoords").mockReturnValue({ pos, inside: -1 });
    editor.view.dom.dispatchEvent(new MouseEvent("mousedown"));
  };
  return { editor, draft, clickAt };
};

describe("blank click", () => {
  it("puts the caret after the draft when it resolves to its end", () => {
    const { editor, draft, clickAt } = setup();
    clickAt(draft.pos + draft.node.nodeSize - 1);
    expect(findDraft(editor)).toBeNull();
    expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    expect(editor.state.selection.from).toBe(3);
  });

  it("puts the caret before the draft when it resolves to its start", () => {
    const { editor, draft, clickAt } = setup();
    clickAt(draft.pos + 1);
    expect(findDraft(editor)).toBeNull();
    expect(getTokensByTree(editor)).toEqual([[A, AND, B]]);
    expect(editor.state.selection.from).toBe(2);
  });
});
