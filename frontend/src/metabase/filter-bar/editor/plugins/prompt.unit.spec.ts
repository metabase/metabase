import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import { OR, createTestExtensions, pill } from "../../test-utils";
import { tokensToContent } from "../document";
import { insertDraftWithColumn } from "../draft/layout";

const A = pill("A");
const B = pill("B");

type SetupOpts = {
  tokens: Token<string>[];
};

const setup = ({ tokens }: SetupOpts) =>
  new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent([tokens]),
  });

const getPromptKind = (editor: Editor) =>
  editor.view.dom.querySelector<HTMLElement>(".prompt")?.dataset.prompt ?? null;

describe("prompt", () => {
  it("shows the long prompt in an empty bar", () => {
    const editor = setup({ tokens: [] });
    expect(getPromptKind(editor)).toBe("long");
  });

  it("shows the short prompt when the caret is at the end of the bar", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setTextSelection(editor.state.doc.content.size);
    expect(getPromptKind(editor)).toBe("short");
  });

  it("is not shown when the caret is not at the end of the bar", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setTextSelection(1);
    expect(getPromptKind(editor)).toBeNull();
  });

  it("is not shown when the last pill is selected", () => {
    const editor = setup({ tokens: [A, OR, B] });
    editor.commands.setNodeSelection(2);
    expect(getPromptKind(editor)).toBeNull();
  });

  it("is not shown while a filter is being typed", () => {
    const editor = setup({ tokens: [] });
    insertDraftWithColumn(
      editor,
      { from: 0, to: 0 },
      {
        type: "column",
        column: { value: "count", label: "Count", icon: "sum" },
        targetTree: 0,
      },
    );
    expect(getPromptKind(editor)).toBeNull();
  });
});
