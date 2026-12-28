import { useCallback, useEffect, useState } from "react";

import type { Card } from "metabase-types/api";

export const useDiscardChangesOnReload = (
  card: Card | undefined,
  onDiscardChanges: () => void,
) => {
  const [replacedCard, setReplacedCard] = useState<Card>();

  // Waits for the reloaded card: discarding sooner runs the old card, and the
  // reloaded card then aborts that run halfway.
  useEffect(() => {
    if (replacedCard !== undefined && card !== replacedCard) {
      setReplacedCard(undefined);
      onDiscardChanges();
    }
  }, [card, replacedCard, onDiscardChanges]);

  return useCallback(() => setReplacedCard(card), [card]);
};
