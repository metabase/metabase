import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { OR, createTestExtensions, pill } from "../../test-utils";
import { tokensToContent } from "../document";
import { insertDraftWithColumn } from "../draft/layout";

const A = pill("A");
const B = pill("B");

type SetupOpts = {
  tokens: Token<string>[];
  focusHotkey?: string;
};

const setup = ({ tokens, focusHotkey }: SetupOpts) =>
  new Editor({
    extensions: createTestExtensions({ focusHotkey }),
    content: tokensToContent([tokens]),
  });

const getPrompt = (editor: Editor) => {
  const element = editor.view.dom.querySelector<HTMLElement>(".prompt");
  if (!element) {
    return null;
  }
  return {
    kind: element.dataset.prompt,
    text: element.dataset.promptText,
  };
};

describe("prompt", () => {
  it("shows the long prompt in an empty bar", () => {
    const editor = setup({ tokens: [] });
    expect(getPrompt(editor)).toEqual({
      kind: "long",
      text: "Start typing to add a filter",
    });
  });

  it("shows the hotkey in the long prompt of a bar that is not focused", () => {
    const editor = setup({ tokens: [], focusHotkey: "F" });
    expect(editor.view.dom.querySelector(".prompt")).toHaveTextContent(
      "Start typing or press F to add a filter",
    );
  });

  it("shows the short prompt when the caret is at the end of the bar", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setTextSelection(editor.state.doc.content.size);
    expect(getPrompt(editor)).toEqual({
      kind: "short",
      text: "Add a filter",
    });
  });

  it("is not shown when the caret is not at the end of the bar", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setTextSelection(1);
    expect(getPrompt(editor)).toBeNull();
  });

  it("is not shown when the last pill is selected", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setNodeSelection(2);
    expect(getPrompt(editor)).toBeNull();
  });

  it.each([
    { name: "in an empty bar", tokens: [] },
    { name: "at the end of the bar", tokens: [A] },
  ])(
    "is not shown after text composed $name before it's in a draft",
    ({ tokens }) => {
      const editor = setup({ tokens });
      editor.view.dispatch(
        editor.state.tr.insertText("か", editor.state.doc.content.size),
      );
      editor.commands.setTextSelection(editor.state.doc.content.size);
      expect(getPrompt(editor)).toBeNull();
    },
  );

  it("is not shown while a filter is being typed", () => {
    const editor = setup({ tokens: [] });
    insertDraftWithColumn(
      editor,
      { from: 0, to: 0 },
      {
        type: "column",
        column: { key: "count", value: "count", label: "Count", icon: "sum" },
        targetTree: 0,
      },
    );
    expect(getPrompt(editor)).toBeNull();
  });
});
