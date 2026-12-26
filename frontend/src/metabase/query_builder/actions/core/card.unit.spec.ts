import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { Api, cardApi } from "metabase/api";
import { defer } from "metabase/utils/promise";
import type { Dataset } from "metabase-types/api";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";

import { loadCard } from "./card";

const CARD_ID = 1;

describe("loadCard", () => {
  let finishQuery = () => {};

  afterEach(() => {
    finishQuery();
  });

  function setup() {
    const queryResult = defer<Dataset>();
    finishQuery = () => queryResult.resolve(createMockDataset());

    let savedCard = createMockCard({ id: CARD_ID, name: "Before the save" });
    fetchMock.get(`path:/api/card/${CARD_ID}`, () => savedCard);
    fetchMock.put(`path:/api/card/${CARD_ID}`, () => {
      savedCard = { ...savedCard, name: "After the save" };
      return savedCard;
    });
    fetchMock.post(`path:/api/card/${CARD_ID}/query`, queryResult.promise);

    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    const { dispatch, getState } = store;
    const queryArgs = { cardId: CARD_ID };

    return {
      openCard: () => loadCard({ cardId: CARD_ID }, { dispatch, getState }),
      startQuery: () =>
        dispatch(cardApi.endpoints.getCardQuery.initiate(queryArgs)),
      isQueryRunning: () =>
        cardApi.endpoints.getCardQuery.select(queryArgs)(getState()).isLoading,
      saveCard: () =>
        dispatch(
          cardApi.endpoints.updateCard.initiate({
            id: CARD_ID,
            name: "After the save",
          }),
        ),
    };
  }

  it("loads saved card after save", async () => {
    const { openCard, saveCard } = setup();
    expect(await openCard()).toMatchObject({ name: "Before the save" });

    await saveCard();

    expect(await openCard()).toMatchObject({ name: "After the save" });
  });

  it("loads saved card after save made while query is still running (metabase#84490)", async () => {
    const { openCard, startQuery, isQueryRunning, saveCard } = setup();
    expect(await openCard()).toMatchObject({ name: "Before the save" });

    startQuery();
    await saveCard();
    const reopenedCard = await openCard();

    expect(isQueryRunning()).toBe(true);
    expect(reopenedCard).toMatchObject({ name: "After the save" });
  });
});
