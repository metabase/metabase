import { Editor } from "@tiptap/core";

import type { Token } from "../../model";
import {
  OR,
  TEST_ADAPTER,
  createTestExtensions,
  getTokensByTree,
  pill,
  selectText,
  type,
} from "../../test-utils";
import type { FilterBarAdapter, IsFilterLocked } from "../../types";
import { placePill, replaceDocument, tokensToContent } from "../document";

const REQ_A = pill("req:a");
const REQ_B = pill("req:b");
const OTHER_A = pill("other:a");

const isRequiredFilter = (filter: string) => filter.startsWith("req:");

const isSoleRequiredFilter: IsFilterLocked<string> = (filter, treeFilters) =>
  isRequiredFilter(filter) && treeFilters.filter(isRequiredFilter).length === 1;

type SetupOpts = {
  tokensByTree: Token<string>[][];
  isLockedFilter?: (treeIndex: number) => IsFilterLocked<string>;
};

const setup = ({
  tokensByTree,
  isLockedFilter = (treeIndex) =>
    treeIndex === 0 ? isSoleRequiredFilter : () => false,
}: SetupOpts) => {
  const adapter: FilterBarAdapter<string> = {
    tree: (treeIndex) => ({
      ...TEST_ADAPTER.tree(treeIndex),
      isLockedFilter: isLockedFilter(treeIndex),
    }),
  };
  const editor = new Editor({
    extensions: createTestExtensions({ getAdapter: () => adapter }),
    content: tokensToContent(tokensByTree),
  });
  return { editor };
};

describe("locked pills plugin", () => {
  it("allows deleting an unlocked pill while keeping the locked pill", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, OTHER_A]] });

    editor.view.dispatch(editor.state.tr.delete(1, 2));

    expect(getTokensByTree(editor)).toEqual([[REQ_A]]);
  });

  it("blocks deleting a locked pill via range selection", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, OTHER_A]] });

    editor.view.dispatch(
      editor.state.tr.delete(0, editor.state.doc.content.size),
    );

    expect(getTokensByTree(editor)).toEqual([[REQ_A, OTHER_A]]);
  });

  it("blocks typing over a selection that includes a locked pill", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, OTHER_A]] });

    selectText(editor, 0, editor.state.doc.content.size);
    type(editor, "x");

    expect(getTokensByTree(editor)).toEqual([[REQ_A, OTHER_A]]);
  });

  it("allows replacing a locked pill with another filter that satisfies the lock rule", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A]] });

    expect(placePill(editor, { from: 0, to: 1 }, REQ_B, 0)).toBe(true);
    expect(getTokensByTree(editor)).toEqual([[REQ_B]]);
  });

  it("blocks replacing a locked pill with a filter that drops the lock constraint", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A]] });

    expect(placePill(editor, { from: 0, to: 1 }, OTHER_A, 0)).toBe(false);
    expect(getTokensByTree(editor)).toEqual([[REQ_A]]);
  });

  it("blocks deleting all satisfying filters at once when multiple are present", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, REQ_B]] });

    editor.view.dispatch(
      editor.state.tr.delete(0, editor.state.doc.content.size),
    );

    expect(getTokensByTree(editor)).toEqual([[REQ_A, REQ_B]]);
  });

  it("allows deleting one of two satisfying filters while keeping the other", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, OR, REQ_B]] });

    editor.view.dispatch(editor.state.tr.delete(2, 3));

    expect(getTokensByTree(editor)).toEqual([[REQ_A, OR]]);
  });

  it("allows dropping locked pills when ALLOW_LOCKED_CHANGE_META is set", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A, OTHER_A]] });

    replaceDocument(editor, []);

    expect(getTokensByTree(editor)).toEqual([[]]);
  });

  it("enforces lock rules independently per tree", () => {
    const { editor } = setup({ tokensByTree: [[REQ_A], [REQ_B]] });

    // Tree 1 has no lock rule, so deleting a pill matching tree 0's rule succeeds.
    editor.view.dispatch(editor.state.tr.delete(2, 3));
    expect(getTokensByTree(editor)).toEqual([[REQ_A]]);

    // Tree 0 still blocks deleting its locked pill.
    editor.view.dispatch(editor.state.tr.delete(0, 1));
    expect(getTokensByTree(editor)).toEqual([[REQ_A]]);
  });
});
