import {
  type ReactNode,
  createContext,
  useContext,
  useMemo,
  useState,
} from "react";

import type { DashCardId } from "metabase-types/api";

import type { CardDraft } from "../CardQuerySidebar/card-draft";

/**
 * PROTOTYPE ("Drop confirmation"): something from the "Add" side panel was dropped on a card,
 * and the card waits for its confirmation before it changes. `draft` is what the card becomes.
 */
export type PendingDrop = { dashcardId: DashCardId; draft: CardDraft };

type PendingDropContextValue = {
  pendingDrop: PendingDrop | null;
  setPendingDrop: (pendingDrop: PendingDrop | null) => void;
  /**
   * PROTOTYPE (Version C): the card that just took a drop, or was made by one. The drop is
   * applied already; the card offers another grouping at its bottom until it is put away.
   */
  groupingCardId: DashCardId | null;
  setGroupingCardId: (dashcardId: DashCardId | null) => void;
};

const PendingDropContext = createContext<PendingDropContextValue>({
  pendingDrop: null,
  setPendingDrop: () => {},
  groupingCardId: null,
  setGroupingCardId: () => {},
});

/** Holds the one drop that waits for its confirmation, for the grid that takes it and its cards. */
export function PendingDropProvider({ children }: { children: ReactNode }) {
  const [pendingDrop, setPendingDrop] = useState<PendingDrop | null>(null);
  const [groupingCardId, setGroupingCardId] = useState<DashCardId | null>(null);
  const value = useMemo(
    () => ({ pendingDrop, setPendingDrop, groupingCardId, setGroupingCardId }),
    [pendingDrop, groupingCardId],
  );
  return (
    <PendingDropContext.Provider value={value}>
      {children}
    </PendingDropContext.Provider>
  );
}

export const usePendingDrop = () => useContext(PendingDropContext);

/** Whether this card waits for the confirmation of a drop */
export const useIsConfirmingDrop = (dashcardId: DashCardId) =>
  usePendingDrop().pendingDrop?.dashcardId === dashcardId;
