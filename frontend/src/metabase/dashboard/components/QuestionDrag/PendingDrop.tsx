import {
  type ReactNode,
  createContext,
  useContext,
  useMemo,
  useState,
} from "react";

import type { DashCardId } from "metabase-types/api";

type PendingDropContextValue = {
  /**
   * PROTOTYPE: the card that just took a drop, or was made by one. The drop is applied already;
   * the card offers another grouping at its bottom until it is put away.
   */
  groupingCardId: DashCardId | null;
  setGroupingCardId: (dashcardId: DashCardId | null) => void;
};

const PendingDropContext = createContext<PendingDropContextValue>({
  groupingCardId: null,
  setGroupingCardId: () => {},
});

/** Holds the card that offers another grouping, for the grid that takes drops and its cards. */
export function PendingDropProvider({ children }: { children: ReactNode }) {
  const [groupingCardId, setGroupingCardId] = useState<DashCardId | null>(null);
  const value = useMemo(
    () => ({ groupingCardId, setGroupingCardId }),
    [groupingCardId],
  );
  return (
    <PendingDropContext.Provider value={value}>
      {children}
    </PendingDropContext.Provider>
  );
}

export const usePendingDrop = () => useContext(PendingDropContext);
