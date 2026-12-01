import { Editor, type JSONContent, Node } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { NodeSelection, TextSelection } from "@tiptap/pm/state";
import StarterKit from "@tiptap/starter-kit";

import { FlexContainer } from "../FlexContainer/FlexContainer";
import { SupportingText } from "../SupportingText/SupportingText";

import { ResizeNode } from "./ResizeNode";

jest.mock("@tiptap/react", () => ({
  __esModule: true,
  ReactNodeViewRenderer:
    () =>
    ({ node }: { node: ProseMirrorNode }) => {
      const dom = document.createElement("div");
      dom.className = `node-${node.type.name}`;
      return { dom, contentDOM: node.isLeaf ? undefined : dom };
    },
  NodeViewWrapper: () => null,
  NodeViewContent: () => null,
}));

const CardEmbed = Node.create({
  name: "cardEmbed",
  group: "block",
  atom: true,
  draggable: true,
  addAttributes() {
    return { id: { default: null } };
  },
  renderHTML() {
    return ["div", { class: "node-cardEmbed" }];
  },
});

const chart = (id: number): JSONContent => ({
  type: "resizeNode",
  content: [{ type: "cardEmbed", attrs: { id } }],
});

const paragraph = (text?: string): JSONContent =>
  text
    ? { type: "paragraph", content: [{ type: "text", text }] }
    : { type: "paragraph" };

function setupEditor(content: JSONContent[]) {
  return new Editor({
    element: document.createElement("div"),
    extensions: [
      StarterKit,
      CardEmbed,
      FlexContainer,
      ResizeNode,
      SupportingText,
    ],
    content: { type: "doc", content },
  });
}

function placeCursorAtStartOfChild(editor: Editor, index: number) {
  let pos = 0;
  for (let i = 0; i < index; i++) {
    pos += editor.state.doc.child(i).nodeSize;
  }
  editor.view.dispatch(
    editor.state.tr.setSelection(
      TextSelection.create(editor.state.doc, pos + 1),
    ),
  );
}

function pressBackspace(editor: Editor) {
  const event = new KeyboardEvent("keydown", { key: "Backspace" });
  editor.view.someProp("handleKeyDown", (handler) =>
    handler(editor.view, event),
  );
}

function getTopLevelTypes(editor: Editor) {
  const types: string[] = [];
  editor.state.doc.forEach((node) => types.push(node.type.name));
  return types;
}

describe("ResizeNode", () => {
  it("removes empty paragraph between two charts on Backspace and selects chart above", () => {
    const editor = setupEditor([chart(1), paragraph(), chart(2), paragraph()]);
    placeCursorAtStartOfChild(editor, 1);

    pressBackspace(editor);

    expect(getTopLevelTypes(editor)).toEqual([
      "resizeNode",
      "resizeNode",
      "paragraph",
    ]);
    const { selection } = editor.state;
    expect(selection).toBeInstanceOf(NodeSelection);
    expect(selection instanceof NodeSelection && selection.node.attrs.id).toBe(
      1,
    );
    editor.destroy();
  });

  it("keeps non-empty paragraph after chart on Backspace", () => {
    const editor = setupEditor([chart(1), paragraph("text"), chart(2)]);
    placeCursorAtStartOfChild(editor, 1);

    pressBackspace(editor);

    expect(editor.state.doc.child(1).toJSON()).toEqual(paragraph("text"));
    editor.destroy();
  });
});
