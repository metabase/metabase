import { skipToken, useGetCardQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { useRouteDataTest } from "../use-route-data-test";

type CardTestRouteParams = {
  cardId: string;
};

export function useRouteCardTest() {
  const params = useParams<CardTestRouteParams>();
  const cardId = Urls.extractEntityId(params.cardId);
  const {
    currentData: card,
    isFetching: isFetchingCard,
    error: cardError,
  } = useGetCardQuery(cardId !== undefined ? { id: cardId } : skipToken);
  const isLoadingCard = isFetchingCard && card === undefined;
  const {
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTest("card", cardId);

  return {
    card,
    test,
    isLoading: isLoadingCard || isLoadingTest,
    error: cardError ?? testError,
  };
}
