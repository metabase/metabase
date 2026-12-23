import type { JSONContent } from "@tiptap/core";

import type { Card, CardId } from "metabase-types/api";

import type { DocumentBackupBody } from "./backup-store";

const CARD_EMBED_NODE_TYPE = "cardEmbed";

function getCardEmbedIds(node: JSONContent): number[] {
  const ownId: unknown = node.attrs?.id;
  const ownIds =
    node.type === CARD_EMBED_NODE_TYPE && typeof ownId === "number"
      ? [ownId]
      : [];
  return [...ownIds, ...(node.content ?? []).flatMap(getCardEmbedIds)];
}

/**
 * Builds what a backup stores for `document`. Of the draft cards, it keeps
 * only those that a chart in `document` refers to.
 */
export function getBackupBody({
  document,
  draftCards,
  draftCardOriginalIds,
}: DocumentBackupBody): DocumentBackupBody {
  const body: DocumentBackupBody = {
    document,
    draftCards: {},
    draftCardOriginalIds: {},
  };

  for (const cardId of new Set(getCardEmbedIds(document))) {
    const draftCard: Card | undefined = draftCards[cardId];
    const originalId: CardId | undefined = draftCardOriginalIds[cardId];
    if (draftCard) {
      body.draftCards[cardId] = draftCard;
      if (originalId !== undefined) {
        body.draftCardOriginalIds[cardId] = originalId;
      }
    }
  }

  return body;
}

function replaceCardEmbedIds(
  node: JSONContent,
  newIds: Map<number, number>,
): JSONContent {
  const ownId: unknown = node.attrs?.id;
  const newId =
    node.type === CARD_EMBED_NODE_TYPE && typeof ownId === "number"
      ? newIds.get(ownId)
      : undefined;

  return {
    ...node,
    ...(newId !== undefined && { attrs: { ...node.attrs, id: newId } }),
    ...(node.content && {
      content: node.content.map((child) => replaceCardEmbedIds(child, newIds)),
    }),
  };
}

/**
 * Gives each draft card of `body` a new id from `generateDraftCardId`, in the
 * cards and in the charts of the document. The ids of a backup come from an
 * earlier page load, so they can be equal to the ids of other draft cards that
 * exist now.
 */
export function withNewDraftCardIds(
  body: DocumentBackupBody,
  generateDraftCardId: () => number,
): DocumentBackupBody {
  const newIds = new Map<number, number>();
  const result: DocumentBackupBody = {
    document: body.document,
    draftCards: {},
    draftCardOriginalIds: {},
  };

  for (const [key, draftCard] of Object.entries(body.draftCards)) {
    const oldId = Number(key);
    const newId = generateDraftCardId();
    const originalId: CardId | undefined = body.draftCardOriginalIds[oldId];
    newIds.set(oldId, newId);
    result.draftCards[newId] = { ...draftCard, id: newId };
    if (originalId !== undefined) {
      result.draftCardOriginalIds[newId] = originalId;
    }
  }

  result.document = replaceCardEmbedIds(body.document, newIds);
  return result;
}
