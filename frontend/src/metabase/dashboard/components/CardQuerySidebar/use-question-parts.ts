import { useEffect, useMemo, useState } from "react";

import { useGetCardQuery } from "metabase/api";
import { selectQuestionFromCardBuilder } from "metabase/metadata-store";
import { loadMetadataForCard } from "metabase/questions/actions";
import { useDispatch, useSelector } from "metabase/redux";
import type { CardId } from "metabase-types/api";

import { readQuestionParts } from "./question-parts";

/**
 * PROTOTYPE: the columns and aggregations of a saved question, loaded when asked for. `parts` is
 * `null` while loading, and for a question that can't be taken apart.
 */
export function useQuestionParts(cardId: CardId) {
  const dispatch = useDispatch();
  const { data: card, isError } = useGetCardQuery({ id: cardId });
  const buildQuestion = useSelector(selectQuestionFromCardBuilder);
  // the question can't be read before the metadata of its tables is here
  const [loadedCardId, setLoadedCardId] = useState<CardId | null>(null);
  useEffect(() => {
    if (card != null) {
      dispatch(loadMetadataForCard(card)).then(() => setLoadedCardId(card.id));
    }
  }, [card, dispatch]);
  const isLoaded = card != null && loadedCardId === card.id;
  const parts = useMemo(
    () => (isLoaded ? readQuestionParts(buildQuestion(card), card.name) : null),
    [isLoaded, card, buildQuestion],
  );
  return { parts, isLoading: !isLoaded && !isError };
}
