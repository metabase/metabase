import { Editor, type JSONContent, Node } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { NodeSelection, TextSelection } from "@tiptap/pm/state";
import StarterKit from "@tiptap/starter-kit";

import { FlexContainer } from "../FlexContainer/FlexContainer";
import { SupportingText } from "../SupportingText/SupportingText";

import {
  RESIZE_NODE_DEFAULT_HEIGHT,
  RESIZE_NODE_MIN_HEIGHT,
  ResizeNode,
} from "./ResizeNode";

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

const pressKey = (editor: Editor, key: string) => {
  const event = new KeyboardEvent("keydown", {
    key,
    bubbles: true,
    cancelable: true,
  });
  editor.view.someProp("handleKeyDown", (handler) =>
    handler(editor.view, event),
  );
};

const createEditor = (docContent: JSONContent[]) =>
  new Editor({
    element: document.createElement("div"),
    extensions: [
      StarterKit,
      CardEmbed,
      FlexContainer,
      ResizeNode,
      SupportingText,
    ],
    content: { type: "doc", content: docContent },
  });

const paragraphAfter: JSONContent = {
  type: "paragraph",
  content: [{ type: "text", text: "after" }],
};

const content: JSONContent[] = [
  { type: "paragraph", content: [{ type: "text", text: "text" }] },
  {
    type: "resizeNode",
    content: [{ type: "cardEmbed", attrs: { id: 1 } }],
  },
];

describe("ResizeNode", () => {
  it("keeps chart wrapped in resize node when Delete is pressed at end of paragraph above it", () => {
    const editor = createEditor(content);
    const endOfParagraph = editor.state.doc.child(0).nodeSize - 1;
    editor.view.dispatch(
      editor.state.tr.setSelection(
        TextSelection.create(editor.state.doc, endOfParagraph),
      ),
    );

    const docBeforeDelete = editor.getJSON();

    pressKey(editor, "Delete");

    expect(editor.getJSON()).toEqual(docBeforeDelete);
    expect(editor.getJSON().content?.[1]).toEqual({
      type: "resizeNode",
      attrs: {
        height: RESIZE_NODE_DEFAULT_HEIGHT,
        minHeight: RESIZE_NODE_MIN_HEIGHT,
      },
      content: [{ type: "cardEmbed", attrs: { id: 1 } }],
    });

    editor.destroy();
  });

  it.each([
    {
      name: "followed by paragraph",
      after: [paragraphAfter],
      expected: [paragraphAfter],
    },
    {
      name: "at end of document",
      after: [],
      expected: [{ type: "paragraph" }],
    },
  ])(
    "removes resize node when its selected chart is deleted $name",
    ({ after, expected }) => {
      const editor = createEditor([...content, ...after]);
      const chartPos = editor.state.doc.child(0).nodeSize + 1;
      editor.view.dispatch(
        editor.state.tr.setSelection(
          NodeSelection.create(editor.state.doc, chartPos),
        ),
      );

      editor.commands.deleteSelection();

      expect(editor.getJSON().content).toEqual([content[0], ...expected]);

      editor.destroy();
    },
  );
});
