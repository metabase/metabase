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
};

const PendingDropContext = createContext<PendingDropContextValue>({
  pendingDrop: null,
  setPendingDrop: () => {},
});

/** Holds the one drop that waits for its confirmation, for the grid that takes it and its cards. */
export function PendingDropProvider({ children }: { children: ReactNode }) {
  const [pendingDrop, setPendingDrop] = useState<PendingDrop | null>(null);
  const value = useMemo(() => ({ pendingDrop, setPendingDrop }), [pendingDrop]);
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
