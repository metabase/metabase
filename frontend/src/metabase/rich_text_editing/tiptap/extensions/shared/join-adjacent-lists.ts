import { Plugin } from "@tiptap/pm/state";
import { canJoin } from "@tiptap/pm/transform";

export function createJoinAdjacentListsPlugin(nodeName: string) {
  return new Plugin({
    appendTransaction: (transactions, _oldState, state) => {
      if (!transactions.some((transaction) => transaction.docChanged)) {
        return null;
      }

      const { doc, tr } = state;
      const joinPositions: number[] = [];

      doc.descendants((node, pos) => {
        const end = pos + node.nodeSize;
        if (
          node.type.name === nodeName &&
          doc.resolve(end).nodeAfter?.type === node.type &&
          canJoin(doc, end)
        ) {
          joinPositions.push(end);
        }
      });

      if (joinPositions.length === 0) {
        return null;
      }

      joinPositions
        .sort((a, b) => b - a)
        .forEach((position) => tr.join(position));

      return tr;
    },
  });
}
