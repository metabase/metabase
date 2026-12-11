import { Extension } from "@tiptap/core";
import { type EditorState, Plugin } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

import { isDraftNode, isPillNode, isThenNode } from "../nodes/types";

const createHiddenThenDecorations = ({ doc }: EditorState) => {
  const thens: { from: number; to: number; pillsBefore: number }[] = [];
  let pillCount = 0;
  doc.descendants((node, pos) => {
    if (isThenNode(node)) {
      thens.push({
        from: pos,
        to: pos + node.nodeSize,
        pillsBefore: pillCount,
      });
    }
    if (isPillNode(node) || isDraftNode(node)) {
      pillCount += 1;
    }
  });
  const decorations = thens
    .filter(({ pillsBefore }, index) => {
      const pillsBeforeNextThen = thens[index + 1]?.pillsBefore ?? pillCount;
      const hasPillInTree = pillsBeforeNextThen > pillsBefore;
      return pillsBefore === 0 || !hasPillInTree;
    })
    .map(({ from, to }) =>
      Decoration.node(from, to, { "data-hidden": "true" }),
    );
  return DecorationSet.create(doc, decorations);
};

/**
 * Every tree but the first starts with a `then` node, even an empty one, so
 * the caret can get into it: before the `then` is the previous tree, after it
 * is its own. Empty trees at the end have no `then` (see `trailingThens`).
 *
 * The word "then" is only drawn when there are filters on both sides of it;
 * otherwise the node is there but takes no width.
 */
export const createHiddenThen = () =>
  Extension.create({
    name: "hiddenThen",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          decorations: createHiddenThenDecorations,
        },
      }),
    ],
  });
