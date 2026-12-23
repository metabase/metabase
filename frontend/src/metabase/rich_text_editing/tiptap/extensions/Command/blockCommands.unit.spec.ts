import { Editor, Node } from "@tiptap/core";
import { StarterKit } from "@tiptap/starter-kit";

import {
  type BlockCommand,
  appendBlock,
  appendCardEmbed,
  isBlockCommand,
} from "./blockCommands";

const CardEmbed = Node.create({
  name: "cardEmbed",
  atom: true,
  addAttributes: () => ({ id: { default: null } }),
  renderHTML: () => ["div"],
});

const ResizeNode = Node.create({
  name: "resizeNode",
  group: "block",
  content: "cardEmbed",
  renderHTML: () => ["div", 0],
});

interface SetupOpts {
  content?: string;
  hasTrailingNode?: boolean;
}

const setup = ({ content = "", hasTrailingNode = true }: SetupOpts = {}) => {
  const editor = new Editor({
    extensions: [
      StarterKit.configure(hasTrailingNode ? {} : { trailingNode: false }),
      CardEmbed,
      ResizeNode,
    ],
    content,
  });

  const getBlockTypes = () =>
    (editor.getJSON().content ?? []).map((block) => block.type);
  const getBlockTexts = () =>
    editor.state.doc.content.content.map((block) => block.textContent);
  const getCursorBlock = () => editor.state.selection.$from.node(1);

  return { editor, getBlockTypes, getBlockTexts, getCursorBlock };
};

describe("blockCommands", () => {
  describe("isBlockCommand", () => {
    it("accepts the formatting commands only", () => {
      expect(isBlockCommand("heading1")).toBe(true);
      expect(isBlockCommand("codeBlock")).toBe(true);
      expect(isBlockCommand("embedQuestion")).toBe(false);
      expect(isBlockCommand("linkTo")).toBe(false);
      expect(isBlockCommand(undefined)).toBe(false);
    });
  });

  describe("appendBlock", () => {
    it.each<{ command: BlockCommand; type: string }>([
      { command: "heading1", type: "heading" },
      { command: "bulletList", type: "bulletList" },
      { command: "orderedList", type: "orderedList" },
      { command: "blockquote", type: "blockquote" },
      { command: "codeBlock", type: "codeBlock" },
    ])(
      "adds a $type block after the last block for $command",
      ({ command, type }) => {
        const { editor, getBlockTypes, getBlockTexts, getCursorBlock } = setup({
          content: "<h1>Title</h1><p>Text</p>",
          hasTrailingNode: false,
        });
        editor.commands.setTextSelection(2);

        expect(appendBlock(editor, command)).toBe(true);

        expect(getBlockTypes()).toEqual(["heading", "paragraph", type]);
        expect(getCursorBlock().type.name).toBe(type);
        expect(getBlockTexts()).toEqual(["Title", "Text", ""]);

        editor.destroy();
      },
    );

    it("sets the heading level", () => {
      const { editor } = setup({ content: "<p>Text</p>" });

      appendBlock(editor, "heading3");

      expect(editor.getJSON().content?.[1]).toMatchObject({
        type: "heading",
        attrs: { level: 3 },
      });

      editor.destroy();
    });

    it("puts the text that the user types next into the new block", () => {
      const { editor, getBlockTypes, getBlockTexts } = setup({
        content: "<p>Text</p>",
      });

      appendBlock(editor, "heading2");
      editor.commands.insertContent("Next");

      expect(getBlockTypes()).toEqual(["paragraph", "heading", "paragraph"]);
      expect(getBlockTexts()).toEqual(["Text", "Next", ""]);

      editor.destroy();
    });

    it("turns an empty last paragraph into the new block", () => {
      const { editor, getBlockTypes } = setup({
        content: "<p>Text</p><p></p>",
        hasTrailingNode: false,
      });

      appendBlock(editor, "codeBlock");

      expect(getBlockTypes()).toEqual(["paragraph", "codeBlock"]);

      editor.destroy();
    });

    it("turns the paragraph of an empty document into the new block", () => {
      const { editor, getBlockTypes } = setup({ hasTrailingNode: false });

      appendBlock(editor, "heading1");

      expect(getBlockTypes()).toEqual(["heading"]);

      editor.destroy();
    });

    it("is removed by one undo step", () => {
      const { editor } = setup({ content: "<p>Text</p>" });
      const before = editor.getJSON();

      appendBlock(editor, "bulletList");
      expect(editor.getJSON()).not.toEqual(before);
      editor.commands.undo();

      expect(editor.getJSON()).toEqual(before);

      editor.destroy();
    });
  });

  describe("appendCardEmbed", () => {
    it("adds the chart after the last block and puts the cursor in a paragraph after it", () => {
      const { editor, getBlockTypes, getCursorBlock } = setup({
        content: "<p>Text</p>",
        hasTrailingNode: false,
      });

      expect(appendCardEmbed(editor, 12)).toBe(true);

      expect(getBlockTypes()).toEqual(["paragraph", "resizeNode", "paragraph"]);
      expect(editor.getJSON().content?.[1]).toMatchObject({
        type: "resizeNode",
        content: [{ type: "cardEmbed", attrs: { id: 12 } }],
      });
      expect(getCursorBlock()).toBe(editor.state.doc.lastChild);

      editor.destroy();
    });

    it("keeps one empty paragraph after the chart when the document ends with one", () => {
      const { editor, getBlockTypes, getCursorBlock } = setup({
        content: "<p>Text</p><p></p>",
      });

      appendCardEmbed(editor, 12);

      expect(getBlockTypes()).toEqual(["paragraph", "resizeNode", "paragraph"]);
      expect(getCursorBlock()).toBe(editor.state.doc.lastChild);

      editor.destroy();
    });

    it("is removed by one undo step", () => {
      const { editor } = setup({ content: "<p>Text</p>" });
      const before = editor.getJSON();

      appendCardEmbed(editor, 12);
      expect(editor.getJSON()).not.toEqual(before);
      editor.commands.undo();

      expect(editor.getJSON()).toEqual(before);

      editor.destroy();
    });
  });
});
