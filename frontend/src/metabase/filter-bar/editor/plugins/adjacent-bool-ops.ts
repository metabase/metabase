import { Extension } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { type EditorState, Plugin } from "@tiptap/pm/state";

import { isBoolOpNode, isOrNode } from "../nodes/types";

type PositionedNode = { node: PmNode; pos: number };

const getBoolOpRuns = (doc: PmNode) => {
  const runs: PositionedNode[][] = [];
  let run: PositionedNode[] = [];
  doc.forEach((node, pos) => {
    if (isBoolOpNode(node)) {
      run.push({ node, pos });
      return;
    }
    if (run.length > 1) {
      runs.push(run);
    }
    run = [];
  });
  if (run.length > 1) {
    runs.push(run);
  }
  return runs;
};

// The `and`s of a run bound the removed pill tighter, so its `or` stays:
// `A and B or C` without `B` is `A or C`.
const getKeptBoolOp = (run: PositionedNode[]) =>
  run.find(({ node }) => isOrNode(node)) ?? run[0];

const removeAdjacentBoolOps = ({ doc, tr: transaction }: EditorState) => {
  const removed = getBoolOpRuns(doc).flatMap((run) => {
    const kept = getKeptBoolOp(run);
    return run.filter((item) => item !== kept);
  });
  if (removed.length === 0) {
    return null;
  }
  removed
    .toReversed()
    .forEach(({ node, pos }) => transaction.delete(pos, pos + node.nodeSize));
  return transaction;
};

/**
 * Keeps one `and` / `or` where an edit leaves several next to each other,
 * e.g. when the pill between them is removed: `A or B or C` without `B` is
 * `A or C`, not `A or or C`.
 */
export const createAdjacentBoolOps = () =>
  Extension.create({
    name: "adjacentBoolOps",
    addProseMirrorPlugins: () => [
      new Plugin({
        appendTransaction: (transactions, _, state) =>
          transactions.some(({ docChanged }) => docChanged)
            ? removeAdjacentBoolOps(state)
            : null,
      }),
    ],
  });
