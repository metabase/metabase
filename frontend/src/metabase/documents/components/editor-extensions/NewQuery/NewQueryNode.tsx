import { type Editor, Node, mergeAttributes } from "@tiptap/core";
import {
  type NodeViewProps,
  NodeViewWrapper,
  ReactNodeViewRenderer,
} from "@tiptap/react";

import { wrapCardEmbed } from "metabase/rich_text_editing/tiptap/extensions/shared/layout";
import type { CardId } from "metabase-types/api";

import { CreateNativeQuestionModal } from "../CardEmbed/modals/CreateNativeQuestionModal";
import { CreateStructuredQuestionModal } from "../CardEmbed/modals/CreateStructuredQuestionModal";

export const NEW_QUERY_NODE_TYPE = "newQuery";

export type NewQueryType = "notebook" | "native";

/** Opens a GUI or SQL editor in the document at the cursor. */
export const insertNewQuery = (editor: Editor, queryType: NewQueryType) =>
  editor
    .chain()
    .focus()
    .insertContent({ type: NEW_QUERY_NODE_TYPE, attrs: { queryType } })
    .run();

/** A query being written in place; it turns into the chart once saved. */
export const NewQueryNode = Node.create({
  name: NEW_QUERY_NODE_TYPE,
  group: "block",
  atom: true,
  draggable: false,
  selectable: false,

  addAttributes() {
    return {
      queryType: { default: "notebook" },
    };
  },

  parseHTML() {
    return [{ tag: 'div[data-type="new-query"]' }];
  },

  renderHTML({ HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(HTMLAttributes, { "data-type": "new-query" }),
    ];
  },

  addNodeView() {
    return ReactNodeViewRenderer(NewQueryNodeView);
  },
});

const NewQueryNodeView = ({
  node,
  editor,
  getPos,
  deleteNode,
}: NodeViewProps) => {
  const isNative = node.attrs.queryType === "native";

  const replaceWithCard = (cardId: CardId) => {
    const pos = getPos();
    if (pos == null) {
      return;
    }
    editor
      .chain()
      .focus()
      .insertContentAt(
        { from: pos, to: pos + node.nodeSize },
        wrapCardEmbed({ type: "cardEmbed", attrs: { id: cardId } }),
      )
      .run();
  };

  return (
    <NodeViewWrapper contentEditable={false} data-testid="document-new-query">
      {isNative ? (
        <CreateNativeQuestionModal
          variant="inline"
          onSave={replaceWithCard}
          onClose={deleteNode}
        />
      ) : (
        <CreateStructuredQuestionModal
          variant="inline"
          onSave={replaceWithCard}
          onClose={deleteNode}
        />
      )}
    </NodeViewWrapper>
  );
};
