import { Editor } from "@tiptap/core";
import Document from "@tiptap/extension-document";
import Paragraph from "@tiptap/extension-paragraph";
import Text from "@tiptap/extension-text";
import { TextSelection } from "@tiptap/pm/state";

import { CustomCodeBlock } from "./CodeBlock";

const createEditor = (content: string) =>
  new Editor({
    extensions: [Document, Paragraph, Text, CustomCodeBlock],
    content,
  });

const pressBackspaceAt = (editor: Editor, position: number) => {
  editor.view.dispatch(
    editor.state.tr.setSelection(
      TextSelection.create(editor.state.doc, position),
    ),
  );
  const event = new KeyboardEvent("keydown", {
    key: "Backspace",
    bubbles: true,
    cancelable: true,
  });
  editor.view.someProp("handleKeyDown", (handler) =>
    handler(editor.view, event),
  );
};

describe("CustomCodeBlock", () => {
  it("turns code block into paragraph on backspace at its start without merging into previous paragraph", () => {
    const editor = createEditor("<p>first</p><pre><code>second</code></pre>");

    pressBackspaceAt(editor, editor.state.doc.child(0).nodeSize + 1);

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({
        type: "paragraph",
        content: [{ type: "text", text: "first" }],
      }),
      expect.objectContaining({
        type: "paragraph",
        content: [{ type: "text", text: "second" }],
      }),
    ]);

    editor.destroy();
  });

  it("turns code block into paragraph on backspace at its start without merging into previous code block", () => {
    const editor = createEditor(
      "<pre><code>third</code></pre><pre><code>fourth</code></pre>",
    );

    pressBackspaceAt(editor, editor.state.doc.child(0).nodeSize + 1);

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({
        type: "codeBlock",
        content: [{ type: "text", text: "third" }],
      }),
      expect.objectContaining({
        type: "paragraph",
        content: [{ type: "text", text: "fourth" }],
      }),
    ]);

    editor.destroy();
  });

  it("keeps code block on backspace inside its text", () => {
    const editor = createEditor("<p>first</p><pre><code>second</code></pre>");

    pressBackspaceAt(editor, editor.state.doc.child(0).nodeSize + 2);

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({ type: "paragraph" }),
      expect.objectContaining({
        type: "codeBlock",
        content: [{ type: "text", text: "second" }],
      }),
    ]);

    editor.destroy();
  });
});
