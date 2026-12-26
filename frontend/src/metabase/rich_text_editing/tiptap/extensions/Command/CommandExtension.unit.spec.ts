import { Editor, type JSONContent, Node } from "@tiptap/core";
import { StarterKit } from "@tiptap/starter-kit";

import {
  type BlockInsertSide,
  CommandExtension,
  type CommandProps,
  runCommandInNewBlock,
} from "./CommandExtension";

const MetabotBlock = Node.create({
  name: "metabot",
  group: "block",
  content: "inline*",
  renderHTML: () => ["div", 0],
});

const ResizeNode = Node.create({
  name: "resizeNode",
  group: "block",
  content: "cardEmbed",
  isolating: true,
  renderHTML: () => ["div", { "data-type": "resizeNode" }, 0],
});

const CardEmbed = Node.create({
  name: "cardEmbed",
  atom: true,
  addAttributes: () => ({ id: { default: null } }),
  renderHTML: () => ["div", { "data-type": "cardEmbed" }],
});

const SmartLink = Node.create({
  name: "smartLink",
  group: "inline",
  inline: true,
  atom: true,
  addAttributes: () => ({
    entityId: { default: null },
    model: { default: null },
  }),
  renderHTML: () => ["span", { "data-type": "smartLink" }],
});

const paragraph = (text?: string): JSONContent => ({
  type: "paragraph",
  ...(text === undefined ? {} : { content: [{ type: "text", text }] }),
});

const chart = (id: number): JSONContent => ({
  type: "resizeNode",
  content: [{ type: "cardEmbed", attrs: { id } }],
});

interface SetupOpts {
  content: JSONContent[] | string;
}

const setup = ({ content }: SetupOpts) => {
  const editor = new Editor({
    extensions: [
      StarterKit.configure({ trailingNode: false }),
      MetabotBlock,
      ResizeNode,
      CardEmbed,
      SmartLink,
      CommandExtension,
    ],
    content: typeof content === "string" ? content : { type: "doc", content },
  });
  const runCommand = CommandExtension.options.suggestion.command;
  if (!runCommand) {
    throw new Error("CommandExtension has no suggestion command");
  }

  return { editor, runCommand };
};

const getBlocks = (editor: Editor) => editor.getJSON().content;

const getBlockPos = (editor: Editor, index: number) => {
  let pos = 0;
  for (let i = 0; i < index; i++) {
    pos += editor.state.doc.child(i).nodeSize;
  }
  return pos;
};

const getCursorBlockIndex = (editor: Editor) =>
  editor.state.selection.$from.index(0);

describe("CommandExtension", () => {
  it("replaces the slash query with a Metabot block for the metabot command", () => {
    const { editor, runCommand } = setup({ content: "<p>/</p>" });

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "metabot" },
    });

    expect(getBlocks(editor)).toEqual([
      expect.objectContaining({ type: "metabot" }),
    ]);
    expect(editor.getText()).not.toContain("/");

    editor.destroy();
  });

  it.each([
    ["heading1", { type: "heading", attrs: { level: 1 } }],
    ["heading2", { type: "heading", attrs: { level: 2 } }],
    ["heading3", { type: "heading", attrs: { level: 3 } }],
    ["bulletList", { type: "bulletList" }],
    ["orderedList", { type: "orderedList" }],
    ["blockquote", { type: "blockquote" }],
    ["codeBlock", { type: "codeBlock" }],
  ])(
    "replaces the slash query with the block of the %s command",
    (command, expectedBlock) => {
      const { editor, runCommand } = setup({ content: "<p>/head</p>" });

      runCommand({ editor, range: { from: 1, to: 6 }, props: { command } });

      expect(getBlocks(editor)).toEqual([
        expect.objectContaining(expectedBlock),
      ]);
      expect(editor.getText()).not.toContain("/head");

      editor.destroy();
    },
  );

  it("keeps the slash and removes the query when the menu changes to the chart picker", () => {
    const { editor, runCommand } = setup({ content: "<p>/cha</p>" });

    runCommand({
      editor,
      range: { from: 1, to: 5 },
      props: { clearQuery: true, switchToEmbedMode: true },
    });

    expect(editor.getText()).toBe("/");

    editor.destroy();
  });

  it("replaces the slash query with a chart", () => {
    const { editor, runCommand } = setup({ content: "<p>/orders</p>" });

    runCommand({
      editor,
      range: { from: 1, to: 8 },
      props: { embedItem: true, entityId: 7, model: "card" },
    });

    expect(getBlocks(editor)).toEqual([expect.objectContaining(chart(7))]);

    editor.destroy();
  });

  it("does not change the document for a command that only changes the menu", () => {
    const { editor, runCommand } = setup({ content: "<p>/</p>" });

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "embedQuestion" },
    });

    expect(editor.getText()).toBe("/");

    editor.destroy();
  });
});

describe("runCommandInNewBlock", () => {
  interface RunOpts {
    content: JSONContent[];
    blockIndex: number;
    side?: BlockInsertSide;
    props?: CommandProps;
  }

  const run = ({
    content,
    blockIndex,
    side = "after",
    props = { command: "heading1" },
  }: RunOpts) => {
    const { editor } = setup({ content });
    const didInsert = runCommandInNewBlock({
      editor,
      blockPos: getBlockPos(editor, blockIndex),
      side,
      props,
    });
    return { editor, didInsert };
  };

  it("adds the block below the given block and puts the cursor in it", () => {
    const { editor, didInsert } = run({
      content: [paragraph("One"), paragraph("Two")],
      blockIndex: 0,
    });

    expect(didInsert).toBe(true);
    expect(getBlocks(editor)).toEqual([
      paragraph("One"),
      { type: "heading", attrs: { level: 1 } },
      paragraph("Two"),
    ]);
    expect(getCursorBlockIndex(editor)).toBe(1);

    editor.destroy();
  });

  it("adds the block above the given block", () => {
    const { editor } = run({
      content: [paragraph("One"), paragraph("Two")],
      blockIndex: 0,
      side: "before",
    });

    expect(getBlocks(editor)).toEqual([
      { type: "heading", attrs: { level: 1 } },
      paragraph("One"),
      paragraph("Two"),
    ]);
    expect(getCursorBlockIndex(editor)).toBe(0);

    editor.destroy();
  });

  it("adds the block below the last block", () => {
    const { editor } = run({
      content: [paragraph("One"), paragraph("Two")],
      blockIndex: 1,
      props: { command: "bulletList" },
    });

    expect(getBlocks(editor)).toEqual([
      paragraph("One"),
      paragraph("Two"),
      expect.objectContaining({ type: "bulletList" }),
    ]);
    expect(getCursorBlockIndex(editor)).toBe(2);

    editor.destroy();
  });

  it("adds the block below a block without text", () => {
    const { editor } = run({
      content: [chart(1), paragraph("Two")],
      blockIndex: 0,
      props: { command: "codeBlock" },
    });

    expect(getBlocks(editor)).toEqual([
      expect.objectContaining(chart(1)),
      expect.objectContaining({ type: "codeBlock" }),
      paragraph("Two"),
    ]);
    expect(getCursorBlockIndex(editor)).toBe(1);

    editor.destroy();
  });

  it.each<BlockInsertSide>(["before", "after"])(
    "uses an empty paragraph as the new block (%s)",
    (side) => {
      const { editor } = run({
        content: [paragraph("One"), paragraph(), paragraph("Three")],
        blockIndex: 1,
        side,
        props: { command: "blockquote" },
      });

      expect(getBlocks(editor)).toEqual([
        paragraph("One"),
        expect.objectContaining({ type: "blockquote" }),
        paragraph("Three"),
      ]);
      expect(getCursorBlockIndex(editor)).toBe(1);

      editor.destroy();
    },
  );

  it("fills an empty document", () => {
    const { editor } = run({ content: [paragraph()], blockIndex: 0 });

    expect(getBlocks(editor)).toEqual([
      { type: "heading", attrs: { level: 1 } },
    ]);

    editor.destroy();
  });

  it("adds a chart as a block of its own", () => {
    const { editor } = run({
      content: [paragraph("One"), paragraph("Two")],
      blockIndex: 0,
      props: { embedItem: true, entityId: 7, model: "card" },
    });

    expect(getBlocks(editor)).toEqual([
      paragraph("One"),
      expect.objectContaining(chart(7)),
      paragraph("Two"),
    ]);

    editor.destroy();
  });

  it("adds a link in a new paragraph", () => {
    const { editor } = run({
      content: [paragraph("One")],
      blockIndex: 0,
      props: { selectItem: true, entityId: 3, model: "dashboard" },
    });

    expect(getBlocks(editor)).toEqual([
      paragraph("One"),
      {
        type: "paragraph",
        content: [
          { type: "smartLink", attrs: { entityId: 3, model: "dashboard" } },
        ],
      },
    ]);

    editor.destroy();
  });

  it("adds a Metabot block", () => {
    const { editor } = run({
      content: [paragraph("One")],
      blockIndex: 0,
      props: { command: "metabot" },
    });

    expect(getBlocks(editor)).toEqual([
      paragraph("One"),
      expect.objectContaining({ type: "metabot" }),
    ]);

    editor.destroy();
  });

  it("removes the new block with one undo step", () => {
    const content = [paragraph("One"), paragraph("Two")];
    const { editor } = run({ content, blockIndex: 0 });
    expect(getBlocks(editor)).toHaveLength(3);

    editor.commands.undo();

    expect(getBlocks(editor)).toEqual(content);

    editor.destroy();
  });

  it("does not change the document for a command that only changes the menu", () => {
    const content = [paragraph("One")];
    const { editor, didInsert } = run({
      content,
      blockIndex: 0,
      props: { command: "embedQuestion" },
    });

    expect(didInsert).toBe(false);
    expect(getBlocks(editor)).toEqual(content);

    editor.destroy();
  });

  it("does not change the document when there is no block at the position", () => {
    const content = [paragraph("One")];
    const { editor } = setup({ content });

    const didInsert = runCommandInNewBlock({
      editor,
      blockPos: editor.state.doc.content.size,
      side: "after",
      props: { command: "heading1" },
    });

    expect(didInsert).toBe(false);
    expect(getBlocks(editor)).toEqual(content);

    editor.destroy();
  });
});
