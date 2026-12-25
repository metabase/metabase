import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import type { EditorState } from "@tiptap/pm/state";
import type { Editor, JSONContent } from "@tiptap/react";

import { cleanupFlexContainerNodes } from "metabase/rich_text_editing/tiptap/extensions/HandleEditorDrop/utils";
import { wrapCardEmbed } from "metabase/rich_text_editing/tiptap/extensions/shared/layout";
import type { CardId } from "metabase-types/api";

/**
 * Updates a card embed node's ID in the ProseMirror editor
 */
export function updateCardEmbedNodeId(
  editorInstance: Editor | null | undefined,
  selectedEmbedIndex: number | null,
  newDraftId: number,
): void {
  if (!editorInstance || selectedEmbedIndex === null) {
    return;
  }

  const { doc } = editorInstance.state;
  const tr = editorInstance.state.tr;
  let nodeCount = 0;
  let updated = false;

  doc.descendants((node: ProseMirrorNode, pos: number) => {
    if (updated) {
      return false;
    }
    if (node.type.name === "cardEmbed") {
      if (nodeCount === selectedEmbedIndex) {
        tr.setNodeMarkup(pos, undefined, {
          ...node.attrs,
          id: newDraftId,
        });
        updated = true;
        return false;
      }
      nodeCount++;
    }
  });

  if (tr.docChanged) {
    editorInstance.view.dispatch(tr);
  }
}

/**
 * Adds a chart below the top-level block with the cursor, or at the end of the document, then
 * selects it and scrolls to it. An empty paragraph there makes room for the chart.
 */
export function insertCardEmbed(
  editor: Editor,
  cardId: CardId,
  {
    isAtEnd = false,
    name = null,
    size = {},
  }: {
    isAtEnd?: boolean;
    /** The chart's title in this document */
    name?: string | null;
    /** The attributes of the node that resizes the chart */
    size?: JSONContent["attrs"];
  } = {},
): void {
  const { doc, selection } = editor.state;
  const { $from } = selection;
  const getBlockEnd = () => ($from.depth > 0 ? $from.after(1) : selection.to);
  const to = isAtEnd ? doc.content.size : getBlockEnd();
  const block = doc.resolve(to).nodeBefore;
  const isEmptyParagraph =
    block?.type.name === "paragraph" && block.content.size === 0;
  const from = isEmptyParagraph ? to - block.nodeSize : to;
  const isLastBlock = to === doc.content.size;
  // the chart is inside the node that resizes it
  const embedPos = from + 1;

  editor
    .chain()
    .insertContentAt({ from, to }, [
      {
        ...wrapCardEmbed({ type: "cardEmbed", attrs: { id: cardId, name } }),
        attrs: size,
      },
      // somewhere to go on writing
      ...(isLastBlock ? [{ type: "paragraph" }] : []),
    ])
    .setNodeSelection(embedPos)
    .run();

  requestAnimationFrame(() => {
    const element = editor.isDestroyed ? null : editor.view.nodeDOM(embedPos);
    if (element instanceof HTMLElement) {
      element.scrollIntoView({ behavior: "smooth", block: "center" });
    }
  });
}

/** Where the chart `embedIndex` is, counting the charts from the start of the document. */
function findCardEmbedPos(editor: Editor, embedIndex: number): number | null {
  const positions: number[] = [];
  editor.state.doc.descendants((node, pos) => {
    if (node.type.name === "cardEmbed") {
      positions.push(pos);
    }
  });
  return positions[embedIndex] ?? null;
}

/**
 * Adds a chart that shows `newCardId` below the chart `embedIndex`, with the same title and
 * height, and selects it.
 */
export function duplicateCardEmbed(
  editor: Editor,
  embedIndex: number,
  newCardId: CardId,
): void {
  const pos = findCardEmbedPos(editor, embedIndex);
  if (pos == null) {
    return;
  }
  const { doc } = editor.state;
  const { parent } = doc.resolve(pos);
  const name: unknown = doc.nodeAt(pos)?.attrs.name;
  editor.commands.setNodeSelection(pos);
  insertCardEmbed(editor, newCardId, {
    name: typeof name === "string" ? name : null,
    // a chart next to others shares their height, and its copy goes below all of them
    size: parent.type.name === "resizeNode" ? parent.attrs : {},
  });
}

/** Takes the chart `embedIndex` out of the document. */
export function deleteCardEmbed(editor: Editor, embedIndex: number): void {
  const pos = findCardEmbedPos(editor, embedIndex);
  if (pos == null) {
    return;
  }
  const { doc, tr } = editor.state;
  const $pos = doc.resolve(pos);
  const isResized = $pos.parent.type.name === "resizeNode";
  const from = isResized ? $pos.before() : pos;
  const node = isResized ? $pos.parent : doc.nodeAt(pos);
  if (node != null) {
    editor.view.dispatch(tr.delete(from, from + node.nodeSize));
    cleanupFlexContainerNodes(editor.view);
  }
}

export const isMetabotBlock = (state: EditorState): boolean =>
  state.selection.$head.parent.type.name === "metabot";

// Commentable node types that existed before `_id` was required
const NODES_WITH_ID = new Set([
  "paragraph",
  "heading",
  "bulletList",
  "orderedList",
  "blockquote",
  "codeBlock",
  "cardEmbed",
  "supportingText",
]);

/**
 * Checks if a document needs a schema migration, in which case it should be considered dirty.
 * Commentable nodes need a persisted `_id` so comments can target them across reloads.
 */
export function doesDocumentNeedMigration(node: JSONContent): boolean {
  if (node.type && NODES_WITH_ID.has(node.type) && !node.attrs?._id) {
    return true;
  }
  if (node.content) {
    return node.content.some((child) => doesDocumentNeedMigration(child));
  }
  return false;
}
