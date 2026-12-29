import { Editor } from "@tiptap/core";

import {
  AND,
  createTestExtensions,
  getTokensByTree,
  pill,
} from "../test-utils";

import { tokensToContent } from "./document";

const A = pill("A");
const B = pill("B");

const setup = () => {
  const editor = new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent([[A, AND, B]]),
  });
  const removeFirstPill = () => {
    editor.commands.setNodeSelection(0);
    editor.commands.deleteSelection();
  };
  const pressUndo = () =>
    editor.view.dom.dispatchEvent(
      new KeyboardEvent("keydown", {
        key: "z",
        ctrlKey: true,
        bubbles: true,
        cancelable: true,
      }),
    );
  const fireHistoryInput = (inputType: string) => {
    const event = new InputEvent("beforeinput", {
      inputType,
      bubbles: true,
      cancelable: true,
    });
    editor.view.dom.dispatchEvent(event);
    return event;
  };
  return { editor, removeFirstPill, pressUndo, fireHistoryInput };
};

describe("undo", () => {
  it("does not undo on Ctrl+Z", () => {
    const { editor, removeFirstPill, pressUndo } = setup();
    removeFirstPill();
    const tokens = getTokensByTree(editor);

    pressUndo();

    expect(getTokensByTree(editor)).toEqual(tokens);
  });

  it.each(["historyUndo", "historyRedo"])(
    "blocks the browser's %s",
    (inputType) => {
      const { fireHistoryInput } = setup();
      expect(fireHistoryInput(inputType).defaultPrevented).toBe(true);
    },
  );

  it("lets other input through", () => {
    const { fireHistoryInput } = setup();
    expect(fireHistoryInput("insertText").defaultPrevented).toBe(false);
  });
});
