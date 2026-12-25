import { Editor, type JSONContent, Node } from "@tiptap/core";
import Document from "@tiptap/extension-document";
import Paragraph from "@tiptap/extension-paragraph";
import Text from "@tiptap/extension-text";

import { DEFAULT_EDITOR_CAPABILITIES } from "metabase/rich_text_editing/tiptap/EditorHost";

import type { CommandOption } from "./types";
import {
  canInsertBlockAtSelection,
  getAllCommandSections,
  matchesCommandQuery,
} from "./utils";

const createContainer = (name: string, content: string) =>
  Node.create({
    name,
    group: "block",
    content,
    renderHTML: () => ["div", 0],
  });

const setup = (block: JSONContent) => {
  const editor = new Editor({
    extensions: [
      Document,
      Paragraph,
      Text,
      createContainer("callout", "paragraph+"),
      createContainer("supportingText", "paragraph+"),
      createContainer("blockquote", "block+"),
    ],
    content: { type: "doc", content: [block] },
  });
  // The first position that holds text.
  editor.commands.setTextSelection(block.type === "paragraph" ? 1 : 2);
  return { editor };
};

const paragraph: JSONContent = {
  type: "paragraph",
  content: [{ type: "text", text: "Text" }],
};

const getOption = (command: string): CommandOption => {
  const option = getAllCommandSections(null, DEFAULT_EDITOR_CAPABILITIES)
    .flatMap((section) => section.items)
    .find((item) => item.command === command);
  if (!option) {
    throw new Error(`No command option for ${command}`);
  }
  return option;
};

describe("matchesCommandQuery", () => {
  it.each([
    { command: "callout", query: "call" },
    { command: "callout", query: "WARN" },
    { command: "collapsibleSection", query: "toggle" },
    { command: "collapsibleSection", query: "collaps" },
    { command: "tableOfContents", query: "toc" },
    { command: "tableOfContents", query: "contents" },
    { command: "heading1", query: "head" },
  ])("finds $command for the query $query", ({ command, query }) => {
    expect(matchesCommandQuery(getOption(command), query)).toBe(true);
  });

  it("does not find an option whose label and keywords do not contain the query", () => {
    expect(matchesCommandQuery(getOption("callout"), "chart")).toBe(false);
    expect(matchesCommandQuery(getOption("heading1"), "toc")).toBe(false);
  });
});

describe("canInsertBlockAtSelection", () => {
  it.each([
    { name: "a paragraph of the document", block: paragraph, expected: true },
    {
      name: "a blockquote",
      block: { type: "blockquote", content: [paragraph] },
      expected: true,
    },
    {
      name: "a callout",
      block: { type: "callout", content: [paragraph] },
      expected: false,
    },
    {
      name: "supporting text",
      block: { type: "supportingText", content: [paragraph] },
      expected: false,
    },
  ])("returns $expected in $name", ({ block, expected }) => {
    const { editor } = setup(block);

    expect(canInsertBlockAtSelection(editor)).toBe(expected);

    editor.destroy();
  });

  it.each(["callout", "collapsibleSection", "tableOfContents"])(
    "does not offer the %s command in a callout",
    (command) => {
      const { editor } = setup({ type: "callout", content: [paragraph] });

      expect(getOption(command).isAllowedAtPosition?.(editor)).toBe(false);

      editor.destroy();
    },
  );
});
