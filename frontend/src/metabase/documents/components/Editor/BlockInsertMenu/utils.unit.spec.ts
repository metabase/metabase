import { Editor, type JSONContent, Node } from "@tiptap/core";
import { StarterKit } from "@tiptap/starter-kit";

import {
  BLOCK_GAP,
  BLOCK_HEIGHT,
  BLOCK_LEFT,
  getBlockTop,
  mockBlockLayout,
} from "./test-utils";
import {
  findTopLevelBlockAtY,
  getHoveredBlock,
  isSameHoveredBlock,
} from "./utils";

const Chart = Node.create({
  name: "resizeNode",
  group: "block",
  content: "paragraph",
  isolating: true,
  renderHTML: () => ["div", 0],
});

const CONTENT: JSONContent[] = [
  {
    type: "heading",
    attrs: { level: 1 },
    content: [{ type: "text", text: "Title" }],
  },
  { type: "paragraph", content: [{ type: "text", text: "Text" }] },
  {
    type: "bulletList",
    content: [
      {
        type: "listItem",
        content: [
          { type: "paragraph", content: [{ type: "text", text: "Item" }] },
        ],
      },
    ],
  },
  {
    type: "resizeNode",
    content: [
      { type: "paragraph", content: [{ type: "text", text: "Caption" }] },
    ],
  },
];

const setup = () => {
  const element = document.createElement("div");
  document.body.appendChild(element);
  const editor = new Editor({
    element,
    extensions: [StarterKit.configure({ trailingNode: false }), Chart],
    content: { type: "doc", content: CONTENT },
  });
  mockBlockLayout(editor);

  const blockPositions: number[] = [];
  editor.state.doc.forEach((_node, pos) => blockPositions.push(pos));

  return { editor, element, blockPositions };
};

describe("BlockInsertMenu utils", () => {
  afterEach(() => {
    jest.restoreAllMocks();
    document.body.innerHTML = "";
  });

  describe("findTopLevelBlockAtY", () => {
    it.each([
      { name: "the first block", index: 0 },
      { name: "a middle block", index: 1 },
      { name: "the last block", index: 3 },
    ])("finds $name under the pointer", ({ index }) => {
      const { editor, blockPositions } = setup();

      const block = findTopLevelBlockAtY(editor, getBlockTop(index) + 1);

      expect(block?.pos).toBe(blockPositions[index]);
      expect(block?.element).toBe(editor.view.dom.children[index]);

      editor.destroy();
    });

    it("finds the nearer block for a position between two blocks", () => {
      const { editor, blockPositions } = setup();
      const gapTop = getBlockTop(0) + BLOCK_HEIGHT;

      expect(findTopLevelBlockAtY(editor, gapTop + 1)?.pos).toBe(
        blockPositions[0],
      );
      expect(findTopLevelBlockAtY(editor, gapTop + BLOCK_GAP - 1)?.pos).toBe(
        blockPositions[1],
      );

      editor.destroy();
    });

    it("finds the first block for a position above all blocks", () => {
      const { editor, blockPositions } = setup();

      expect(findTopLevelBlockAtY(editor, -50)?.pos).toBe(blockPositions[0]);

      editor.destroy();
    });

    it("finds the last block for a position below all blocks", () => {
      const { editor, blockPositions } = setup();

      expect(findTopLevelBlockAtY(editor, 10_000)?.pos).toBe(blockPositions[3]);

      editor.destroy();
    });
  });

  describe("getHoveredBlock", () => {
    it("aligns to the first line of text of a block with text", () => {
      const { editor, element, blockPositions } = setup();
      const coordsAtPos = jest
        .spyOn(editor.view, "coordsAtPos")
        .mockReturnValue({ top: 70, bottom: 90, left: 0, right: 0 });

      const block = getHoveredBlock(editor, element, getBlockTop(2) + 1);

      // list > item > paragraph
      expect(coordsAtPos).toHaveBeenCalledWith(blockPositions[2] + 3);
      expect(block).toEqual({
        pos: blockPositions[2],
        top: 80,
        left: BLOCK_LEFT,
        isHeading: false,
      });

      editor.destroy();
    });

    it("aligns to the top of a block that does not start with text", () => {
      const { editor, element, blockPositions } = setup();
      const coordsAtPos = jest.spyOn(editor.view, "coordsAtPos");

      const block = getHoveredBlock(editor, element, getBlockTop(3) + 1);

      expect(coordsAtPos).not.toHaveBeenCalled();
      expect(block).toEqual({
        pos: blockPositions[3],
        top: getBlockTop(3) + 16,
        left: BLOCK_LEFT,
        isHeading: false,
      });

      editor.destroy();
    });

    it("marks a heading", () => {
      const { editor, element } = setup();

      expect(getHoveredBlock(editor, element, 1)?.isHeading).toBe(true);

      editor.destroy();
    });
  });

  describe("isSameHoveredBlock", () => {
    const block = { pos: 1, top: 2, left: 3, isHeading: false };

    it("compares the position and the place of two blocks", () => {
      expect(isSameHoveredBlock(block, { ...block })).toBe(true);
      expect(isSameHoveredBlock(block, { ...block, pos: 5 })).toBe(false);
      expect(isSameHoveredBlock(block, { ...block, top: 5 })).toBe(false);
      expect(isSameHoveredBlock(block, null)).toBe(false);
      expect(isSameHoveredBlock(null, null)).toBe(true);
    });
  });
});
