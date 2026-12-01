import { Editor } from "@tiptap/core";

import type { Token } from "../model";
import {
  AND,
  CLOSE,
  OPEN,
  OR,
  editPillAt,
  findDraft,
  getStages,
  pill,
  type,
} from "../test-utils";

import {
  getStageAt,
  normalizeDocument,
  placePillAt,
  tokensToContent,
} from "./document";
import { createEditorExtensions } from "./extensions";

const A = pill("A");
const B = pill("B");
const C = pill("C");

type SetupOpts = {
  stages: Token<string>[][];
};

const setup = ({ stages }: SetupOpts) => {
  const editor = new Editor({
    extensions: createEditorExtensions({ caretClassName: "caret" }),
    content: tokensToContent(stages),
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
  it("keeps the stages on the way through the document", () => {
    const stages = [[A, AND, OPEN, B, OR, C, CLOSE], [pill("D")]];
    const { editor } = setup({ stages });
    expect(getStages(editor)).toEqual(stages);
  });

  it("keeps empty stages", () => {
    const stages = [[], [A], [], [B]];
    const { editor } = setup({ stages });
    expect(getStages(editor)).toEqual(stages);
  });

  it("parts the stages with a then node", () => {
    const { editor } = setup({ stages: [[A], [], [B]] });
    expect(getNodeNames(editor)).toEqual(["pill", "then", "then", "pill"]);
  });

  describe("normalizeDocument", () => {
    it("keeps a normalized document as it is", () => {
      const { editor } = setup({ stages: [[A, OR, B]] });
      const { state } = editor;
      normalizeDocument(editor);
      expect(editor.state).toBe(state);
    });

    it("removes a dangling bool op", () => {
      const { editor } = setup({ stages: [[A, AND]] });
      normalizeDocument(editor);
      expect(getStages(editor)).toEqual([[A]]);
    });

    it("removes a draft and keeps the pills", () => {
      const { editor } = setup({ stages: [[A]] });
      editor.commands.setTextSelection(1);
      type(editor, "x");
      normalizeDocument(editor);
      expect(findDraft(editor)).toBeNull();
      expect(getStages(editor)).toEqual([[A]]);
    });

    it("puts back a pill that is being edited", () => {
      const { editor } = setup({ stages: [[A, OR, B]] });
      editPillAt(editor, 0, A);
      normalizeDocument(editor);
      expect(findDraft(editor)).toBeNull();
      expect(getStages(editor)).toEqual([[A, OR, B]]);
    });
  });

  it.each([
    { pos: 0, stage: 0 },
    { pos: 1, stage: 0 },
    { pos: 2, stage: 1 },
    { pos: 3, stage: 1 },
  ])("finds stage $stage at $pos", ({ pos, stage }) => {
    const { editor } = setup({ stages: [[A], [B]] });
    expect(getStageAt(editor.state.doc, pos)).toBe(stage);
  });

  it("replaces the pill at the position with the placed one", () => {
    const { editor } = setup({ stages: [[A, AND, B]] });
    placePillAt(editor, 0, C, 0);
    expect(getStages(editor)).toEqual([[C, AND, B]]);
  });
});
