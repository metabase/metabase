import { Editor } from "@tiptap/core";

import type { Token } from "../model";
import {
  AND,
  CLOSE,
  OPEN,
  OR,
  createTestExtensions,
  editPillAt,
  findDraft,
  getTokensByTree,
  pill,
  type,
} from "../test-utils";

import {
  getExternalEditorRange,
  getTreeIndexAt,
  normalizeDocument,
  placePill,
  tokensToContent,
} from "./document";

const A = pill("A");
const B = pill("B");
const C = pill("C");

type SetupOpts = {
  tokensByTree: Token<string>[][];
};

const setup = ({ tokensByTree }: SetupOpts) => {
  const editor = new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent(tokensByTree),
  });
  return { editor };
};

const getNodeNames = (editor: Editor) => {
  const names: string[] = [];
  editor.state.doc.descendants((node) => {
    if (node.isInline) {
      names.push(node.type.name);
    }
  });
  return names;
};

describe("document", () => {
  it("keeps the trees on the way through the document", () => {
    const tokensByTree = [[A, AND, OPEN, B, OR, C, CLOSE], [pill("D")]];
    const { editor } = setup({ tokensByTree });
    expect(getTokensByTree(editor)).toEqual(tokensByTree);
  });

  it("keeps empty trees", () => {
    const tokensByTree = [[], [A], [], [B]];
    const { editor } = setup({ tokensByTree });
    expect(getTokensByTree(editor)).toEqual(tokensByTree);
  });

  it("parts the trees with a then node", () => {
    const { editor } = setup({ tokensByTree: [[A], [], [B]] });
    expect(getNodeNames(editor)).toEqual(["pill", "then", "then", "pill"]);
  });

  it("has no then for empty trees at the end", () => {
    const { editor } = setup({ tokensByTree: [[A], [], []] });
    expect(getNodeNames(editor)).toEqual(["pill"]);
  });

  describe("normalizeDocument", () => {
    it("keeps a normalized document as it is", () => {
      const { editor } = setup({ tokensByTree: [[A, OR, B]] });
      const { state } = editor;
      normalizeDocument(editor);
      expect(editor.state).toBe(state);
    });

    it("removes a dangling bool op", () => {
      const { editor } = setup({ tokensByTree: [[A, AND]] });
      normalizeDocument(editor);
      expect(getTokensByTree(editor)).toEqual([[A]]);
    });

    it("removes a draft and keeps the pills", () => {
      const { editor } = setup({ tokensByTree: [[A]] });
      editor.commands.setTextSelection(1);
      type(editor, "x");
      normalizeDocument(editor);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A]]);
    });

    it("puts back a pill that is being edited", () => {
      const { editor } = setup({ tokensByTree: [[A, OR, B]] });
      editPillAt(editor, 0, A);
      normalizeDocument(editor);
      expect(findDraft(editor)).toBeNull();
      expect(getTokensByTree(editor)).toEqual([[A, OR, B]]);
    });
  });

  it.each([
    { pos: 0, treeIndex: 0 },
    { pos: 1, treeIndex: 0 },
    { pos: 2, treeIndex: 1 },
    { pos: 3, treeIndex: 1 },
  ])("finds tree $treeIndex at $pos", ({ pos, treeIndex }) => {
    const { editor } = setup({ tokensByTree: [[A], [B]] });
    expect(getTreeIndexAt(editor.state.doc, pos)).toBe(treeIndex);
  });

  describe("external editor range", () => {
    const placeFromExternalEditor = (editor: Editor, filter?: string) =>
      placePill(
        editor,
        getExternalEditorRange(editor, {
          editor: "custom-expression",
          filter,
          pos: 0,
          targetTree: 0,
        }),
        C,
        0,
      );

    it("replaces the edited pill", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      placeFromExternalEditor(editor, "A");
      expect(getTokensByTree(editor)).toEqual([[C, AND, B]]);
    });

    it("adds a new filter before the pill at its position", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      placeFromExternalEditor(editor);
      expect(getTokensByTree(editor)).toEqual([[C, A, AND, B]]);
    });
  });
});
