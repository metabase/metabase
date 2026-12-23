import { Editor, type JSONContent } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";

import { Callout } from "../Callout/Callout";
import {
  CollapsibleSection,
  CollapsibleSummary,
} from "../CollapsibleSection/CollapsibleSection";
import { CustomStarterKit } from "../CustomStarterKit/CustomStarterKit";

import { getTableOfContentsEntries } from "./utils";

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

const heading = (level: number, text: string, id: string): JSONContent => ({
  type: "heading",
  attrs: { level, _id: id },
  content: text ? [{ type: "text", text }] : undefined,
});

const paragraph = (text: string): JSONContent => ({
  type: "paragraph",
  content: [{ type: "text", text }],
});

const setup = (content: JSONContent[]) => {
  const editor = new Editor({
    element: document.createElement("div"),
    extensions: [
      CustomStarterKit,
      Callout,
      CollapsibleSummary,
      CollapsibleSection,
    ],
    content: { type: "doc", content },
  });
  const entries = getTableOfContentsEntries(editor.state.doc);
  editor.destroy();
  return { entries };
};

describe("getTableOfContentsEntries", () => {
  it("returns no entries for a document with no headings", () => {
    const { entries } = setup([paragraph("Only text")]);

    expect(entries).toEqual([]);
  });

  it("returns the headings in document order with their ids", () => {
    const { entries } = setup([
      heading(1, "Overview", "h-1"),
      paragraph("Text"),
      heading(2, "Details", "h-2"),
    ]);

    expect(entries).toEqual([
      { id: "h-1", pos: 0, text: "Overview", depth: 0 },
      { id: "h-2", pos: 16, text: "Details", depth: 1 },
    ]);
  });

  it("measures the depth from the highest heading level in the document", () => {
    const { entries } = setup([
      heading(2, "Section", "h-1"),
      heading(4, "Deep", "h-2"),
      heading(3, "Sub-section", "h-3"),
    ]);

    expect(entries.map(({ text, depth }) => ({ text, depth }))).toEqual([
      { text: "Section", depth: 0 },
      { text: "Deep", depth: 2 },
      { text: "Sub-section", depth: 1 },
    ]);
  });

  it("leaves out the headings that have no text", () => {
    const { entries } = setup([
      heading(1, "", "h-1"),
      heading(1, "Named", "h-2"),
    ]);

    expect(entries.map((entry) => entry.text)).toEqual(["Named"]);
  });

  it("includes the headings inside callouts and collapsible sections", () => {
    const { entries } = setup([
      { type: "callout", content: [heading(2, "In a callout", "h-1")] },
      {
        type: "collapsibleSection",
        attrs: { open: false },
        content: [
          {
            type: "collapsibleSummary",
            content: [{ type: "text", text: "Summary" }],
          },
          heading(2, "In a section", "h-2"),
        ],
      },
    ]);

    expect(entries.map((entry) => entry.text)).toEqual([
      "In a callout",
      "In a section",
    ]);
  });
});
