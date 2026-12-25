import { Editor, Node } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";

import { Callout } from "../Callout/Callout";
import {
  CollapsibleSection,
  CollapsibleSummary,
} from "../CollapsibleSection/CollapsibleSection";
import { CustomStarterKit } from "../CustomStarterKit/CustomStarterKit";
import { TableOfContents } from "../TableOfContents/TableOfContents";

import { CommandExtension } from "./CommandExtension";

jest.mock("@tiptap/react", () => ({
  __esModule: true,
  ReactNodeViewRenderer:
    () =>
    ({ node }: { node: ProseMirrorNode }) => {
      const dom = document.createElement("div");
      return { dom, contentDOM: node.isLeaf ? undefined : dom };
    },
  NodeViewWrapper: () => null,
  NodeViewContent: () => null,
}));

const MetabotBlock = Node.create({
  name: "metabot",
  group: "block",
  content: "inline*",
  renderHTML: () => ["div", 0],
});

const setup = () => {
  const editor = new Editor({
    extensions: [
      CustomStarterKit.configure({ trailingNode: false }),
      MetabotBlock,
      Callout,
      CollapsibleSummary,
      CollapsibleSection,
      TableOfContents,
      CommandExtension,
    ],
    content: "<p>/</p>",
  });
  const runCommand = CommandExtension.options.suggestion.command;
  if (!runCommand) {
    throw new Error("CommandExtension has no suggestion command");
  }

  return { editor, runCommand };
};

describe("CommandExtension", () => {
  it("replaces the slash query with a Metabot block for the metabot command", () => {
    const { editor, runCommand } = setup();

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "metabot" },
    });

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({ type: "metabot" }),
    ]);
    expect(editor.getText()).not.toContain("/");

    editor.destroy();
  });

  it("replaces the slash query with a callout that holds the cursor", () => {
    const { editor, runCommand } = setup();

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "callout" },
    });
    editor.commands.insertContent("Note");

    expect(editor.getJSON().content).toEqual([
      {
        type: "callout",
        attrs: expect.objectContaining({ variant: "info" }),
        content: [
          expect.objectContaining({
            type: "paragraph",
            content: [{ type: "text", text: "Note" }],
          }),
        ],
      },
    ]);

    editor.destroy();
  });

  it("replaces the slash query with a collapsible section that is expanded for this user, and puts the cursor in its summary", () => {
    const { editor, runCommand } = setup();

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "collapsibleSection" },
    });
    editor.commands.insertContent("Summary");

    expect(editor.getJSON().content).toEqual([
      {
        type: "collapsibleSection",
        attrs: { _id: expect.any(String) },
        content: [
          {
            type: "collapsibleSummary",
            content: [{ type: "text", text: "Summary" }],
          },
          expect.objectContaining({ type: "paragraph" }),
        ],
      },
    ]);

    editor.destroy();
  });

  it("replaces the slash query with a table of contents and a paragraph for the cursor", () => {
    const { editor, runCommand } = setup();

    runCommand({
      editor,
      range: { from: 1, to: 2 },
      props: { command: "tableOfContents" },
    });
    editor.commands.insertContent("After");

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({ type: "tableOfContents" }),
      expect.objectContaining({
        type: "paragraph",
        content: [{ type: "text", text: "After" }],
      }),
    ]);

    editor.destroy();
  });
});
