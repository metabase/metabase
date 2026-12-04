import { Editor } from "@tiptap/core";

import { AND, createTestExtensions, getStages, pill } from "../test-utils";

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
  return { editor, removeFirstPill };
};

describe("undo", () => {
  it("brings back a removed pill with its filter", () => {
    const { editor, removeFirstPill } = setup();
    removeFirstPill();
    editor.commands.undo();
    expect(getStages(editor)[0][0]).toBe(A);
  });
});
