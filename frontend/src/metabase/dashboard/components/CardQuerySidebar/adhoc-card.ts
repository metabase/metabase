import * as Lib from "metabase-lib";
import type { Card, CardId, TableId } from "metabase-types/api";

// PROTOTYPE: a card built on the dashboard isn't a saved question. It lives on the dashboard card
// under a negative id, as new dashboard cards do, until the dashboard is saved.
let nextAdhocCardId = -1;

export function generateAdhocCardId(): CardId {
  return nextAdhocCardId--;
}

/** Whether `card` was built on the dashboard and has no saved question behind it yet. */
export function isAdhocCard(card: object): boolean {
  return "id" in card && typeof card.id === "number" && card.id < 0;
}

/** A card with a query changed on the dashboard since the dashboard was last saved. */
export type EditedCard = Card & { hasEditedQuery: true };

/** Whether what `card` shows isn't saved yet: a new card, or a saved one edited on the dashboard. */
export function hasUnsavedQuery(card: object): boolean {
  return (
    isAdhocCard(card) ||
    ("hasEditedQuery" in card && card.hasEditedQuery === true)
  );
}

/**
 * PROTOTYPE: where a series reads its rows: a table id, or `card__<id>` for a
 * saved question or metric. Master no longer has these "virtual table" ids, so
 * the card builder keeps them here.
 */
export type SourceId = number | `card__${number}`;

export const getQuestionVirtualTableId = (cardId: CardId): SourceId =>
  `card__${cardId}`;

export function getQuestionIdFromVirtualTableId(
  sourceId: SourceId | string | number,
): CardId | null {
  if (typeof sourceId !== "string" || !sourceId.startsWith("card__")) {
    return null;
  }
  const cardId = Number(sourceId.slice("card__".length));
  return Number.isInteger(cardId) ? cardId : null;
}

/** The source of `query`: its saved question, else its table */
export function getSourceTableOrCardId(query: Lib.Query): SourceId | null {
  const cardId = Lib.primarySourceCardId(query);
  return cardId != null
    ? getQuestionVirtualTableId(cardId)
    : Lib.primarySourceTableId(query);
}

/**
 * `sourceId` for the functions that take a table id. The cljs functions behind
 * them still take a `card__<id>` string, but their TypeScript type on master
 * takes only a number, so a source id has to pass as one.
 */
export const toLegacyTableId = (sourceId: SourceId): TableId =>
  // a `card__<id>` string passes as a number: see above
  sourceId as unknown as TableId;
