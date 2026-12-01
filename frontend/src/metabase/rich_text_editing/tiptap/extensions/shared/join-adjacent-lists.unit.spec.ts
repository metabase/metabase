import { Editor, type JSONContent } from "@tiptap/core";

import { CustomStarterKit } from "../CustomStarterKit/CustomStarterKit";

const setup = (content: string) => {
  const editor = new Editor({ extensions: [CustomStarterKit], content });
  const firstListSize = editor.state.doc.child(0).nodeSize;
  editor.commands.setTextSelection(firstListSize + 1);
  return editor;
};

const pressBackspace = (editor: Editor) => {
  const event = new KeyboardEvent("keydown", { key: "Backspace" });
  editor.view.someProp("handleKeyDown", (handler) =>
    handler(editor.view, event),
  );
};

const getStructure = (editor: Editor) =>
  editor.getJSON().content?.map((node: JSONContent) => ({
    type: node.type,
    items: node.content?.map((item) => item.content?.[0].content?.[0].text),
  }));

describe("createJoinAdjacentListsPlugin", () => {
  it.each([
    ["orderedList", "ol"],
    ["bulletList", "ul"],
  ])(
    "joins %s split by empty paragraph when paragraph is removed with Backspace",
    (type, tag) => {
      const editor = setup(
        `<${tag}><li><p>a</p></li><li><p>b</p></li></${tag}><p></p><${tag}><li><p>c</p></li></${tag}>`,
      );

      pressBackspace(editor);

      expect(getStructure(editor)).toEqual([
        { type, items: ["a", "b", "c"] },
        { type: "paragraph", items: undefined },
      ]);
      editor.destroy();
    },
  );

  it("keeps lists of different types apart", () => {
    const editor = setup(
      "<ol><li><p>a</p></li></ol><p></p><ul><li><p>b</p></li></ul>",
    );

    pressBackspace(editor);

    expect(getStructure(editor)).toEqual([
      { type: "orderedList", items: ["a"] },
      { type: "bulletList", items: ["b"] },
      { type: "paragraph", items: undefined },
    ]);
    editor.destroy();
  });
});
