import { Editor } from "@tiptap/core";

import { type Token, isPillToken } from "../model";
import {
  AND,
  CLOSE,
  OPEN,
  OR,
  and,
  createTestExtensions,
  editPillAt,
  findDraft,
  getTokensByTree,
  leaf,
  or,
  pill,
  type,
} from "../test-utils";

import {
  documentToTokensWithPositions,
  getExternalEditorRange,
  getTreeIndexAt,
  normalizeDocument,
  placePill,
  previewExternalEditorChange,
  replaceDocument,
  tokensToContent,
} from "./document";
import { setExternalEditorTarget } from "./plugins/external-editor-target";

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

  describe("external editor target", () => {
    const D = pill("D");

    const openAt = (editor: Editor, pos: number, filter?: string) =>
      editor.view.dispatch(
        setExternalEditorTarget(editor.state.tr, {
          pos,
          filter,
          treeIndex: getTreeIndexAt(editor.state.doc, pos),
          isLost: false,
        }),
      );

    const getPillPos = (editor: Editor, filter: string) =>
      documentToTokensWithPositions<string>(editor.state.doc)
        .flat()
        .find(({ token }) => isPillToken(token) && token.filter === filter)
        ?.pos ?? -1;

    const placeFromExternalEditor = (editor: Editor) => {
      const range = getExternalEditorRange(editor.state);
      expect(range).not.toBeNull();
      if (range) {
        placePill(editor, range, D, 0);
      }
    };

    it("replaces the edited pill", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      openAt(editor, 0, "A");
      placeFromExternalEditor(editor);
      expect(getTokensByTree(editor)).toEqual([[D, AND, B]]);
    });

    it("adds a new filter before the pill at its position", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      openAt(editor, 0);
      placeFromExternalEditor(editor);
      expect(getTokensByTree(editor)).toEqual([[D, A, AND, B]]);
    });

    it("follows the edited pill when a filter is added before it", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      openAt(editor, getPillPos(editor, "B"), "B");
      placePill(editor, { from: 0, to: 0 }, C, 0);
      placeFromExternalEditor(editor);
      expect(getTokensByTree(editor)).toEqual([[C, A, AND, D]]);
    });

    it("loses the edited pill when another pill takes its place", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      openAt(editor, 0, "A");
      placePill(
        editor,
        { from: 0, to: editor.state.doc.nodeAt(0)?.nodeSize ?? 0 },
        C,
        0,
      );
      expect(getExternalEditorRange(editor.state)).toBeNull();
    });

    it("loses a new filter's position when the host replaces the document", () => {
      const { editor } = setup({ tokensByTree: [[A, AND, B]] });
      openAt(editor, 0);
      replaceDocument(editor, [[A, AND, B]]);
      expect(getExternalEditorRange(editor.state)).toBeNull();
    });

    it("previews a filter in an OR group without changing the document", () => {
      const { editor } = setup({
        tokensByTree: [[A, AND, OPEN, B, OR, C, CLOSE]],
      });
      openAt(editor, getPillPos(editor, "C"), "C");
      expect(previewExternalEditorChange(editor.state, D, 0)).toEqual({
        type: "ok",
        tree: and(leaf("A"), or(leaf("B"), leaf("D"))),
      });
      expect(getTokensByTree(editor)).toEqual([
        [A, AND, OPEN, B, OR, C, CLOSE],
      ]);
    });

    it("previews a new filter after a pending OR", () => {
      const { editor } = setup({ tokensByTree: [[A, OR]] });
      openAt(editor, editor.state.doc.content.size);
      expect(previewExternalEditorChange(editor.state, D, 0)).toEqual({
        type: "ok",
        tree: or(leaf("A"), leaf("D")),
      });
    });
  });
});
