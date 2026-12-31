import { Editor } from "@tiptap/core";

import { fireEvent } from "__support__/ui";

import type { Token } from "../../model";
import {
  AND,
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
import { exitDraftAtCaret } from "../draft/actions";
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

const removeFirstPill = (editor: Editor) => {
  editor.commands.setNodeSelection(0);
  editor.commands.deleteSelection();
};

const pressUndo = (editor: Editor) =>
  editor.view.dom.dispatchEvent(
    new KeyboardEvent("keydown", {
      key: "z",
      ctrlKey: true,
      bubbles: true,
      cancelable: true,
    }),
  );

const isPageUndoAllowed = (editor: Editor) =>
  editor.view.dom.hasAttribute("data-undo-history-passthrough");

const fireHistoryInput = (editor: Editor, inputType: string) => {
  const event = new InputEvent("beforeinput", {
    inputType,
    bubbles: true,
    cancelable: true,
  });
  editor.view.dom.dispatchEvent(event);
  return event;
};

const cut = (editor: Editor) =>
  fireEvent.cut(editor.view.dom, {
    clipboardData: { clearData: () => {}, setData: () => {} },
  });

describe("undo", () => {
  it("does not undo on Ctrl+Z", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    removeFirstPill(editor);
    const tokens = getTokensByTree(editor);

    pressUndo(editor);

    expect(getTokensByTree(editor)).toEqual(tokens);
  });

  it("lets the page undo when there are no pending edits", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    expect(isPageUndoAllowed(editor)).toBe(true);
  });

  it("keeps the page from undoing while there is a draft", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    editor.commands.setTextSelection(1);
    type(editor, "s");
    expect(isPageUndoAllowed(editor)).toBe(false);

    exitDraftAtCaret(editor, "rollback");
    expect(findDraft(editor)).toBeNull();
    expect(isPageUndoAllowed(editor)).toBe(true);
  });

  it("keeps the page from undoing while the filters aren't valid", () => {
    const { editor } = setup({ tokensByTree: [[A, OR]] });
    expect(isPageUndoAllowed(editor)).toBe(false);
  });

  it("removes a typed connector on Ctrl+Z before the page undo", () => {
    const { editor } = setup({ tokensByTree: [[A]] });
    editor.commands.setTextSelection(1);
    type(editor, "and ");
    expect(getTokensByTree(editor)).toEqual([[A, AND]]);
    expect(isPageUndoAllowed(editor)).toBe(false);

    pressUndo(editor);

    expect(getTokensByTree(editor)).toEqual([[A]]);
    expect(isPageUndoAllowed(editor)).toBe(true);
  });

  it("lets the page undo right after a filter next to an and is removed", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    editor.commands.setNodeSelection(2);
    editor.commands.deleteSelection();
    expect(getTokensByTree(editor)).toEqual([[A, AND]]);
    expect(isPageUndoAllowed(editor)).toBe(true);
  });

  it("restores a filter removed after an or on Ctrl+Z", () => {
    const { editor } = setup({ tokensByTree: [[A, OR, B]] });
    editor.commands.setNodeSelection(2);
    editor.commands.deleteSelection();
    expect(getTokensByTree(editor)).toEqual([[A, OR]]);

    pressUndo(editor);

    expect(getTokensByTree(editor)).toEqual([[A, OR, B]]);
    expect(isPageUndoAllowed(editor)).toBe(true);
  });

  it.each(["historyUndo", "historyRedo"])(
    "blocks the browser's %s",
    (inputType) => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      expect(fireHistoryInput(editor, inputType).defaultPrevented).toBe(true);
    },
  );

  it("lets other input through", () => {
    const { editor } = setup({ tokensByTree: [[A, AND, B]] });
    expect(fireHistoryInput(editor, "insertText").defaultPrevented).toBe(false);
  });
});

describe("cut", () => {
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
