import { Editor, type JSONContent } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";

import { CustomStarterKit } from "../CustomStarterKit/CustomStarterKit";

import { CollapsibleSection, CollapsibleSummary } from "./CollapsibleSection";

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

const paragraph = (text?: string): JSONContent => ({
  type: "paragraph",
  attrs: { _id: `p-${text ?? "empty"}` },
  ...(text ? { content: [{ type: "text", text }] } : {}),
});

const section = (
  summary: string | undefined,
  body: JSONContent[],
): JSONContent => ({
  type: "collapsibleSection",
  attrs: { _id: "section" },
  content: [
    {
      type: "collapsibleSummary",
      ...(summary ? { content: [{ type: "text", text: summary }] } : {}),
    },
    ...body,
  ],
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

const setup = (content: JSONContent[]) => {
  const editor = new Editor({
    element: document.createElement("div"),
    extensions: [
      CustomStarterKit.configure({ trailingNode: false }),
      CollapsibleSummary,
      CollapsibleSection,
    ],
    content: { type: "doc", content },
  });
  return { editor };
};

// The summary of a section at the start of the document opens at position 1.
const SUMMARY_START = 2;

describe("CollapsibleSection", () => {
  it("loads and writes a section without a change", () => {
    const content = [
      section("Summary", [paragraph("Hidden")]),
      paragraph("After"),
    ];
    const { editor } = setup(content);

    expect(editor.getJSON().content).toEqual(content);

    editor.destroy();
  });

  it("moves to a new first paragraph of the content on Enter in the summary", () => {
    const { editor } = setup([section("Summary", [paragraph("Body")])]);
    editor.commands.setTextSelection(SUMMARY_START + "Summary".length);

    pressKey(editor, "Enter");
    editor.commands.insertContent("New");

    expect(editor.getJSON().content).toEqual([
      {
        type: "collapsibleSection",
        attrs: { _id: "section" },
        content: [
          {
            type: "collapsibleSummary",
            content: [{ type: "text", text: "Summary" }],
          },
          expect.objectContaining({
            type: "paragraph",
            content: [{ type: "text", text: "New" }],
          }),
          paragraph("Body"),
        ],
      },
    ]);

    editor.destroy();
  });

  it("turns the section into plain blocks on Backspace at the start of the summary", () => {
    const { editor } = setup([
      section("Summary", [paragraph("One"), paragraph("Two")]),
    ]);
    editor.commands.setTextSelection(SUMMARY_START);

    pressKey(editor, "Backspace");

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({
        type: "paragraph",
        content: [{ type: "text", text: "Summary" }],
      }),
      paragraph("One"),
      paragraph("Two"),
    ]);

    editor.destroy();
  });

  it("leaves one paragraph when Backspace removes a section with no content", () => {
    const { editor } = setup([section(undefined, [paragraph()])]);
    editor.commands.setTextSelection(SUMMARY_START);

    pressKey(editor, "Backspace");

    expect(editor.getJSON().content).toEqual([
      expect.objectContaining({ type: "paragraph" }),
    ]);
    expect(editor.getJSON().content?.[0].content).toBeUndefined();

    editor.destroy();
  });

  it("does not handle Backspace in the middle of the summary", () => {
    const content = [section("Summary", [paragraph("Body")])];
    const { editor } = setup(content);
    editor.commands.setTextSelection(SUMMARY_START + 3);

    pressKey(editor, "Backspace");

    expect(editor.getJSON().content).toEqual(content);

    editor.destroy();
  });
});
