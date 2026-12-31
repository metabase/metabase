import fetchMock from "fetch-mock";

import type {
  Card,
  CardId,
  CardQueryMetadata,
  CardType,
  CollectionItem,
  DashboardId,
  Dataset,
  FieldValue,
  GetPublicCard,
  ParameterId,
  ParameterValues,
  TableId,
} from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { PERMISSION_ERROR } from "./constants";
import type { MockResponse } from "./types";
import {
  getRouteRequests,
  parseObjectRequestBody,
  parseRequestBody,
} from "./util";

export function setupCardEndpoints(card: Card) {
  fetchMock.get(`path:/api/card/${card.id}`, card, {
    name: `card-${card.id}-get`,
  });
  fetchMock.put(
    `path:/api/card/${card.id}`,
    async (call) => {
      const lastCall = fetchMock.callHistory.lastCall(call.url);
      return createMockCard(await lastCall?.request?.json());
    },
    { name: `card-${card.id}-put` },
  );
  setupCardSeriesEndpoint(card.id);
}

/**
 * Answers `GET /api/card/:id` with `response`. A function can hold the answer
 * until the test resolves a promise, and a number answers with that status.
 * With `delay`, it answers after that many milliseconds.
 */
export function setupGetCardEndpoint(
  cardId: CardId,
  response: MockResponse<Card | number>,
  { delay }: { delay?: number } = {},
) {
  fetchMock.get(`path:/api/card/${cardId}`, response, {
    name: `card-${cardId}-get-response`,
    ...(delay != null ? { delay } : {}),
  });
}

export function setupGetCardEndpointError(
  cardId: CardId,
  { status, message }: { status: number; message: string },
) {
  fetchMock.get(
    `path:/api/card/${cardId}`,
    { status, body: message },
    { name: `card-${cardId}-get-error` },
  );
}

export function setupCardSeriesEndpoint(cardId: CardId, series: Card[] = []) {
  fetchMock.get(`path:/api/card/${cardId}/series`, series, {
    name: `card-${cardId}-series`,
  });
}

export function setupDeleteCardEndpoint(cardId: CardId) {
  fetchMock.delete(`path:/api/card/${cardId}`, 204);
}

/**
 * With `repeat`, answers only that many PUT requests with the error. Later
 * requests go to the next matching route, such as the one of
 * `setupCardEndpoints` registered after it.
 */
export function setupUpdateCardEndpointWithError(
  cardId: CardId,
  {
    status = 500,
    body = {},
    repeat,
  }: { status?: number; body?: object; repeat?: number } = {},
) {
  fetchMock.put(`path:/api/card/${cardId}`, { status, body }, { repeat });
}

export type CardsDashboardsResponse = {
  card_id: CardId;
  dashboards: (
    | { id: DashboardId; name: string; error?: string }
    | { error: "unreadable-dashboard" }
  )[];
}[];

/**
 * Answers `POST /api/cards/dashboards` for a request for exactly `cardIds`.
 */
export function setupCardsDashboardsEndpoint(
  cardIds: CardId[],
  response: CardsDashboardsResponse,
) {
  fetchMock.post("path:/api/cards/dashboards", response, {
    body: { card_ids: cardIds },
  });
}

function removeTrashedItem(trashedItems: CollectionItem[], cardId: CardId) {
  const index = trashedItems.findIndex((item) => item.id === cardId);
  if (index >= 0) {
    trashedItems.splice(index, 1);
  }
}

/**
 * Answers `DELETE /api/card/:id` for each of `cardIds`. The handler removes
 * the card from `trashedItems`, which it changes in place, so pass the list
 * that `setupCollectionItemsEndpoint` serves for the trash.
 */
export function setupDeleteTrashedCardEndpoints(
  trashedItems: CollectionItem[],
  cardIds: CardId[],
) {
  cardIds.forEach((cardId) => {
    fetchMock.delete(`path:/api/card/${cardId}`, () => {
      removeTrashedItem(trashedItems, cardId);
      return 204;
    });
  });
}

/**
 * Answers `PUT /api/card/:id` for each of `cardIds`, the way the backend
 * restores a card: a body with `archived: false` removes the card from
 * `trashedItems`, which it changes in place. A request with another body gets
 * a 400.
 */
export function setupRestoreTrashedCardEndpoints(
  trashedItems: CollectionItem[],
  cardIds: CardId[],
) {
  cardIds.forEach((cardId) => {
    fetchMock.put(`path:/api/card/${cardId}`, (call) => {
      const body = parseObjectRequestBody(call);
      if (body.archived !== false) {
        return 400;
      }
      removeTrashedItem(trashedItems, cardId);
      return { id: cardId, archived: false };
    });
  });
}

export function setupCardByEntityIdEndpoints(card: Card) {
  fetchMock.get(`path:/api/card/${card.entity_id}`, card, {
    name: `card-entity-${card.entity_id}-get`,
  });
  fetchMock.put(
    `path:/api/card/${card.entity_id}`,
    async (call) => {
      const lastCall = fetchMock.callHistory.lastCall(call.url);
      return createMockCard(await lastCall?.request?.json());
    },
    { name: `card-entity-${card.entity_id}-put` },
  );
  fetchMock.get(`path:/api/card/${card.entity_id}/series`, [], {
    name: `card-entity-${card.entity_id}-series`,
  });
}

export function setupCardQueryMetadataEndpoint(
  card: Card,
  metadata: CardQueryMetadata,
) {
  fetchMock.get(`path:/api/card/${card.id}/query_metadata`, metadata, {
    name: `card-${card.id}-query-metadata`,
  });
}

export function setupCardQueryMetadataEndpointError(card: Card) {
  fetchMock.get(`path:/api/card/${card.id}/query_metadata`, 500, {
    name: `card-${card.id}-query-metadata`,
  });
}

export function setupCardsEndpoints(cards: Card[]) {
  fetchMock.get({
    url: "path:/api/card",
    response: cards,
    name: "cards-list",
  });
  setupCardCreateEndpoint();
  cards.forEach((card) => setupCardEndpoints(card));
}

export function setupCardsUsingModelEndpoint(card: Card, usedBy: Card[] = []) {
  fetchMock.get({
    url: "path:/api/card",
    query: { f: "using_model", model_id: card.id },
    response: usedBy,
  });
}

export function setupCardsForTableEndpoint(
  tableId: TableId,
  cards: Card[] = [],
) {
  fetchMock.get({
    url: "path:/api/card",
    query: { f: "table", model_id: tableId },
    response: cards,
  });
}

export function setupCardsByTypeEndpoint(type: CardType, cards: Card[]) {
  fetchMock.get({
    url: "path:/api/card",
    query: { type },
    response: cards,
  });
}

export function setupCardCreateEndpoint() {
  fetchMock.post(
    "path:/api/card",
    async (call) => {
      const lastCall = fetchMock.callHistory.lastCall(call.url);
      return createMockCard(await lastCall?.request?.json());
    },
    { name: "card-create" },
  );
}

type CardStoreOpts = {
  cards?: Card[];
  /**
   * The id of the card that POST /api/card creates. Without it, the store does
   * not answer POST /api/card.
   */
  createdCardId?: CardId;
  /**
   * Builds the created card from the request body, or returns `undefined` to
   * reject the request with a 400.
   */
  buildCreatedCard?: (body: Record<string, unknown>) => Card | undefined;
  /**
   * Builds the updated card from the stored card and the PUT body, or returns
   * `undefined` to reject the request with a 400. By default, the body is
   * merged into the stored card.
   */
  updateCard?: (
    storedCard: Card,
    body: Record<string, unknown>,
  ) => Card | undefined;
};

/**
 * Serves cards from a store that the write handlers change, the way the
 * backend stores a write: PUT stores the card that `updateCard` builds, and
 * POST stores the card it creates. A card that is not in the store gets a 404.
 *
 * Register it before `setupCardEndpoints` and `setupCardCreateEndpoint`:
 * fetch-mock answers with the first route that matches.
 */
export function setupCardStoreEndpoints({
  cards: initialCards = [],
  createdCardId,
  buildCreatedCard = (body) =>
    createMockCard(Object.assign({}, body, { id: createdCardId })),
  updateCard = (storedCard, body) => Object.assign({}, storedCard, body),
}: CardStoreOpts) {
  const cards = new Map(initialCards.map((card) => [card.id, card]));
  const cardIds = [
    ...cards.keys(),
    ...(createdCardId != null ? [createdCardId] : []),
  ];
  const getRouteName = (cardId: CardId) => `card-store-${cardId}-put`;
  const createRouteName = `card-store-create-${createdCardId}`;
  const notFound = { status: 404, body: {} };

  cardIds.forEach((cardId) => {
    fetchMock.get(
      `path:/api/card/${cardId}`,
      () => cards.get(cardId) ?? notFound,
      { name: `card-store-${cardId}-get` },
    );
    fetchMock.put(
      `path:/api/card/${cardId}`,
      (call) => {
        const storedCard = cards.get(cardId);
        if (storedCard == null) {
          return notFound;
        }
        const updatedCard = updateCard(
          storedCard,
          parseObjectRequestBody(call),
        );
        if (updatedCard == null) {
          return { status: 400, body: {} };
        }
        cards.set(cardId, updatedCard);
        return updatedCard;
      },
      { name: getRouteName(cardId) },
    );
  });

  if (createdCardId != null) {
    fetchMock.post(
      "path:/api/card",
      (call) => {
        const createdCard = buildCreatedCard(parseObjectRequestBody(call));
        if (createdCard == null) {
          return { status: 400, body: {} };
        }
        cards.set(createdCardId, createdCard);
        return createdCard;
      },
      { name: createRouteName },
    );
  }

  const updateRouteNames = new Set(cardIds.map(getRouteName));

  return {
    /** The card as the store keeps it now, or `undefined` if it is not stored. */
    getCard: (cardId: CardId) => cards.get(cardId),
    /** The PUT requests for the stored cards, in the order they arrived. */
    getUpdateRequests: () =>
      fetchMock.callHistory
        .calls()
        .filter((call) => updateRouteNames.has(call.route?.config.name ?? ""))
        .map((call) => ({
          url: new URL(call.url).pathname,
          body: parseObjectRequestBody(call),
        })),
    /** The POST bodies, in the order they arrived. */
    getCreateRequests: () =>
      fetchMock.callHistory.calls(createRouteName).map(parseObjectRequestBody),
  };
}

export function setupUnauthorizedCardEndpoints(card: Card) {
  fetchMock.get(`path:/api/card/${card.id}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
  fetchMock.get(`path:/api/card/${card.id}/query_metadata`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

export function setupUnauthorizedCardsEndpoints(cards: Card[]) {
  cards.forEach((card) => setupUnauthorizedCardEndpoints(card));
}

/**
 * Makes the card's own endpoints (the card, its query metadata, and running its
 * query) all return 403, i.e. a card the current user has no access to at all.
 */
export function setupForbiddenCardEndpoints(cardId: CardId) {
  fetchMock.get(`path:/api/card/${cardId}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
  fetchMock.get(`path:/api/card/${cardId}/query_metadata`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
  fetchMock.post(`path:/api/card/${cardId}/query`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

/**
 * Makes the card's own endpoints return 404, i.e. a card that was permanently
 * deleted.
 */
export function setupNotFoundCardEndpoints(cardId: CardId) {
  fetchMock.get(`path:/api/card/${cardId}`, {
    status: 404,
    body: "Not found.",
  });
  fetchMock.get(`path:/api/card/${cardId}/query_metadata`, {
    status: 404,
    body: "Not found.",
  });
  fetchMock.post(`path:/api/card/${cardId}/query`, {
    status: 404,
    body: "Not found.",
  });
}

type SetupCardQueryEndpointsOpts = {
  /**
   * Return the request's parameters in `json_query.parameters`, as the real
   * API does. The query builder compares them with the next-run parameters.
   */
  echoParameters?: boolean;
};

export function setupCardQueryEndpoints(
  card: Card,
  // A promise holds the response until the test resolves it. A function
  // builds the response for each request.
  dataset: MockResponse<Dataset> | Promise<Dataset>,
  { echoParameters = false }: SetupCardQueryEndpointsOpts = {},
) {
  if (!echoParameters) {
    fetchMock.post(`path:/api/card/${card.id}/query`, dataset);
    return;
  }

  fetchMock.post(`path:/api/card/${card.id}/query`, async (call) => {
    const resolvedDataset =
      typeof dataset === "function" ? await dataset(call) : await dataset;
    const body = parseObjectRequestBody(call);
    const parameters = "parameters" in body ? body.parameters : [];
    return {
      ...resolvedDataset,
      json_query: { ...resolvedDataset.json_query, parameters },
    };
  });
}

/**
 * Answers `POST /api/card/:id/query` the way the query processor does when a
 * query fails: the status code (500 by default) and a body with the error
 * message.
 */
export function setupCardQueryErrorEndpoint(
  card: Card,
  { status = 500, error }: { status?: number; error: string },
) {
  fetchMock.post(`path:/api/card/${card.id}/query`, {
    status,
    body: { status: "failed", error },
  });
}

type CardQueryRequest = {
  cardId: CardId;
  body: unknown;
};

/**
 * Answers `POST /api/card/:id/query` for every card with the dataset, or the
 * status code, that `getResponse` returns for the request.
 */
export function setupCardQueriesEndpoint(
  getResponse: (request: CardQueryRequest) => Dataset | number,
) {
  const routeName = "card-queries";
  fetchMock.post(
    "express:/api/card/:cardId/query",
    (call) =>
      getResponse({
        cardId: Number(call.expressParams?.cardId),
        body: parseRequestBody(call),
      }),
    { name: routeName },
  );

  return {
    /** The card queries, in the order they arrived. */
    getRequests: () => getRouteRequests(routeName),
  };
}

export function setupCardPivotQueryEndpoint(
  card: Card,
  response: MockResponse<Dataset | Promise<Dataset>>,
) {
  fetchMock.post(`path:/api/card/pivot/${card.id}/query`, response, {
    name: `card-${card.id}-pivot-query`,
  });
}

export function setupCardQueryDownloadEndpoint(card: Card, type: string) {
  fetchMock.post(`path:/api/card/${card.id}/query/${type}`, {});
}

export function setupCardPublicLinkEndpoints(cardId: CardId) {
  fetchMock.post(`path:/api/card/${cardId}/public_link`, {
    id: cardId,
    uuid: "mock-uuid",
  });
  fetchMock.delete(`path:/api/card/${cardId}/public_link`, {
    id: cardId,
  });
}

export function setupListPublicCardsEndpoint(publicCards: GetPublicCard[]) {
  fetchMock.get("path:/api/card/public", publicCards);
}

export function setupCardDashboardsEndpoint(
  cardId: CardId,
  dashboards: { id: DashboardId; name: string; enable_embedding: boolean }[],
) {
  fetchMock.get(`path:/api/card/${cardId}/dashboards`, dashboards, {
    name: `card-${cardId}-dashboards`,
  });
}

export function setupCardParameterValuesEndpoint({
  cardId,
  parameterId,
  parameterValues,
}: {
  cardId: CardId;
  parameterId: ParameterId;
  parameterValues: ParameterValues;
}) {
  fetchMock.get(
    `path:/api/card/${cardId}/params/${parameterId}/values`,
    parameterValues,
  );
}

export function setupCardParameterRemappingEndpoint({
  cardId,
  parameterId,
  remappings,
}: {
  cardId: CardId;
  parameterId: ParameterId;
  remappings: FieldValue[];
}) {
  fetchMock.get(
    `path:/api/card/${cardId}/params/${parameterId}/remapping`,
    ({ url }) => {
      const value = new URL(url).searchParams.get("value");
      return (
        remappings.find(
          ([remappedValue]) => String(remappedValue) === value,
        ) ?? [value]
      );
    },
  );
}

export function setupCardParameterSearchEndpoint({
  cardId,
  parameterId,
  query,
  parameterValues,
}: {
  cardId: CardId;
  parameterId: ParameterId;
  query: string;
  parameterValues: ParameterValues;
}) {
  fetchMock.get(
    `path:/api/card/${cardId}/params/${parameterId}/search/${encodeURIComponent(query)}`,
    parameterValues,
  );
}
