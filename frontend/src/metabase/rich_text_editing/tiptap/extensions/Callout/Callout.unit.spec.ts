import { Editor, type JSONContent } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";

import { CustomStarterKit } from "../CustomStarterKit/CustomStarterKit";

import { Callout, getCalloutVariant } from "./Callout";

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

const setup = (content: JSONContent[]) => {
  const editor = new Editor({
    element: document.createElement("div"),
    extensions: [CustomStarterKit.configure({ trailingNode: false }), Callout],
    content: { type: "doc", content },
  });
  return { editor };
};

describe("Callout", () => {
  it("loads and writes a callout with rich content without a change", () => {
    const content: JSONContent[] = [
      {
        type: "callout",
        attrs: { variant: "warning", _id: "callout" },
        content: [
          {
            type: "paragraph",
            attrs: { _id: "p" },
            content: [
              { type: "text", text: "Careful " },
              { type: "text", text: "now", marks: [{ type: "bold" }] },
            ],
          },
          {
            type: "bulletList",
            attrs: { _id: "list" },
            content: [
              {
                type: "listItem",
                content: [
                  {
                    type: "paragraph",
                    attrs: { _id: "item" },
                    content: [{ type: "text", text: "Item" }],
                  },
                ],
              },
            ],
          },
        ],
      },
    ];
    const { editor } = setup(content);

    expect(editor.getJSON().content).toEqual(content);

    editor.destroy();
  });

  it("uses the info variant by default", () => {
    const { editor } = setup([
      { type: "callout", content: [{ type: "paragraph" }] },
    ]);

    expect(editor.getJSON().content?.[0].attrs).toMatchObject({
      variant: "info",
    });

    editor.destroy();
  });
});

describe("getCalloutVariant", () => {
  it.each(["info", "success", "warning", "error"])(
    "returns the known variant %s",
    (variant) => {
      expect(getCalloutVariant(variant)).toBe(variant);
    },
  );

  it.each([undefined, null, "shiny", 3])(
    "returns the default variant for %p",
    (value) => {
      expect(getCalloutVariant(value)).toBe("info");
    },
  );
});
