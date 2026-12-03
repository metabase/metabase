import type { CardId } from "metabase-types/api";

/**
 * PROTOTYPE: the "Series" section of the visualization editor's Data tab is a
 * drop target for questions dragged from the dashboard's "Add questions"
 * sidebar. The dashboard handles every drop, so the editor registers here what
 * a drop on its Series section does.
 */
export const EDITOR_SERIES_DROP_ID = "editor-series";

let dropHandler: ((cardId: CardId) => void) | null = null;

export function setEditorSeriesDropHandler(
  handler: ((cardId: CardId) => void) | null,
) {
  dropHandler = handler;
}

export function dropOnEditorSeries(cardId: CardId) {
  dropHandler?.(cardId);
}

/** The question of a drag from the "Add questions" sidebar, if it is one */
export function getDraggedCardId(data: unknown): CardId | null {
  return typeof data === "object" &&
    data != null &&
    "kind" in data &&
    data.kind === "question" &&
    "cardId" in data &&
    typeof data.cardId === "number"
    ? data.cardId
    : null;
}
