import type { CardId } from "metabase-types/api";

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
