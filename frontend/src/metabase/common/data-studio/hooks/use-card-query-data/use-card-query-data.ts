import {
  skipToken,
  useGetAdhocQueryQuery,
  useGetCardQueryQuery,
} from "metabase/api";
import type { Card, Dataset } from "metabase-types/api";

export function useCardQueryData(
  card: Card,
  { skip = false }: { skip?: boolean } = {},
): { data: Dataset | undefined; error: unknown; isLoading: boolean } {
  const {
    currentData: cardData,
    error: cardError,
    isFetching: isLoadingCardData,
  } = useGetCardQueryQuery(
    skip ? skipToken : card.id != null ? { cardId: card.id } : skipToken,
  );
  const {
    currentData: adhocData,
    error: adhocError,
    isFetching: isLoadingAdhocData,
  } = useGetAdhocQueryQuery(
    skip ? skipToken : card.id == null ? card.dataset_query : skipToken,
  );

  return {
    data: cardData ?? adhocData,
    error: cardError ?? adhocError,
    isLoading: isLoadingCardData || isLoadingAdhocData,
  };
}
