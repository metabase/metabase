import { Extension } from "@tiptap/core";
import { type EditorState, Plugin } from "@tiptap/pm/state";

import { isThenNode } from "../nodes/types";

const removeTrailingThens = ({ doc, tr: transaction }: EditorState) => {
  const from = doc.children
    .slice(0, doc.children.findLastIndex((node) => !isThenNode(node)) + 1)
    .reduce((pos, node) => pos + node.nodeSize, 0);
  const to = doc.content.size;
  return from < to ? transaction.delete(from, to) : null;
};

/**
 * Removes `then`s left at the end of the document by an edit, e.g. when the
 * last pill of a tree is removed, so the caret can't end up in an empty tree
 * after a hidden `then`.
 */
export const createTrailingThens = () =>
  Extension.create({
    name: "trailingThens",
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: (transactions, _, state) =>
          transactions.some(({ docChanged }) => docChanged)
            ? removeTrailingThens(state)
            : null,
      }),
    ],
  });
