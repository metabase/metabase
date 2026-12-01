import { Editor } from "@tiptap/core";
import Document from "@tiptap/extension-document";
import Paragraph from "@tiptap/extension-paragraph";
import Text from "@tiptap/extension-text";

import { PlainLink } from "./PlainLink";

function setup(content: string) {
  return new Editor({
    extensions: [Document, Paragraph, Text, PlainLink],
    content,
  });
}

function typeText(editor: Editor, from: number, to: number, text: string) {
  const { view } = editor;
  const getDefaultTr = () => view.state.tr.insertText(text, from, to);
  const isHandled = view.someProp("handleTextInput", (handleTextInput) =>
    handleTextInput(view, from, to, text, getDefaultTr),
  );
  if (!isHandled) {
    view.dispatch(getDefaultTr());
  }
}

const link = {
  type: "link",
  attrs: expect.objectContaining({ href: "https://example.com" }),
};

describe("PlainLink", () => {
  it("keeps link when typing over fully selected link text", () => {
    const editor = setup('<p><a href="https://example.com">foo</a></p>');

    typeText(editor, 1, 4, "b");

    expect(editor.getJSON().content?.[0].content).toEqual([
      { type: "text", text: "b", marks: [link] },
    ]);
    editor.destroy();
  });

  it("keeps link when typing over end of link text", () => {
    const editor = setup('<p><a href="https://example.com">foo</a> bar</p>');

    typeText(editor, 2, 4, "x");

    expect(editor.getJSON().content?.[0].content).toEqual([
      { type: "text", text: "fx", marks: [link] },
      { type: "text", text: " bar" },
    ]);
    editor.destroy();
  });

  it("does not link text typed over selection extending past link", () => {
    const editor = setup('<p><a href="https://example.com">foo</a> bar</p>');

    typeText(editor, 1, 6, "x");

    expect(editor.getJSON().content?.[0].content).toEqual([
      { type: "text", text: "xar" },
    ]);
    editor.destroy();
  });

  it("does not link text typed at end of link", () => {
    const editor = setup('<p><a href="https://example.com">foo</a></p>');

    typeText(editor, 4, 4, "x");

    expect(editor.getJSON().content?.[0].content).toEqual([
      { type: "text", text: "foo", marks: [link] },
      { type: "text", text: "x" },
    ]);
    editor.destroy();
  });
});
