import { skipToken, useGetCardQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { useRouteDataTest } from "../use-route-data-test";

type CardTestRouteParams = {
  cardId: string;
};

export function useRouteCard() {
  const params = useParams<CardTestRouteParams>();
  const cardId = Urls.extractEntityId(params.cardId);
  const {
    currentData: card,
    isFetching,
    error,
  } = useGetCardQuery(cardId !== undefined ? { id: cardId } : skipToken);

  return {
    cardId,
    card,
    isLoading: isFetching && card === undefined,
    error,
  };
}

export function useRouteCardTest() {
  const {
    cardId,
    card,
    isLoading: isLoadingCard,
    error: cardError,
  } = useRouteCard();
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
