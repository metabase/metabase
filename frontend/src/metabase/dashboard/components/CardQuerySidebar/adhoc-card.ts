import type { Card, CardId } from "metabase-types/api";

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
