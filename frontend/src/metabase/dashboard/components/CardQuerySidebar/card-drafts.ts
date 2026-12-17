import { useSyncExternalStore } from "react";

import type { DashCardId } from "metabase-types/api";

import type { CardDraft } from "./card-draft";

// PROTOTYPE: in memory only. After a reload a card's series and groupings are read back from the
// queries of the questions on the card.
const drafts = new Map<DashCardId, CardDraft>();
const listeners = new Set<() => void>();

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function rememberCardDraft(dashcardId: DashCardId, draft: CardDraft) {
  drafts.set(dashcardId, draft);
  listeners.forEach((listener) => listener());
}

export function getRememberedCardDraft(dashcardId: DashCardId) {
  return drafts.get(dashcardId);
}

/** The series and groupings last edited on a dashboard card, if any were in this session. */
export function useRememberedCardDraft(dashcardId: DashCardId) {
  return useSyncExternalStore(subscribe, () => drafts.get(dashcardId));
}

export function forgetCardDraft(dashcardId: DashCardId) {
  if (drafts.delete(dashcardId)) {
    listeners.forEach((listener) => listener());
  }
}

export function forgetCardDrafts() {
  drafts.clear();
  listeners.forEach((listener) => listener());
}
