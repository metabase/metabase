import fetchMock from "fetch-mock";

import type { CardId, DashCardId, GoalSourceResults } from "metabase-types/api";

import type { MockResponse } from "./types";

type StatusCode = number;

export function setupGoalSourceResultsEndpoint(
  response: MockResponse<GoalSourceResults | StatusCode> = {},
) {
  fetchMock.post("path:/api/dynamic-goal/values", response, {
    name: "goal-source-results",
  });
}

export function setupPublicDashcardGoalSourceResultsEndpoint({
  cardId,
  dashcardId,
  response,
  uuid,
}: {
  cardId: CardId;
  dashcardId: DashCardId;
  response: MockResponse<GoalSourceResults | StatusCode>;
  uuid: string;
}) {
  fetchMock.get(
    `path:/api/public/dashboard/${uuid}/dashcard/${dashcardId}/card/${cardId}/goal-values`,
    response,
    { name: "public-dashcard-goal-source-results" },
  );
}

export function setupPublicCardGoalSourceResultsEndpoint({
  uuid,
  response,
}: {
  uuid: string;
  response: MockResponse<GoalSourceResults | StatusCode>;
}) {
  fetchMock.get(`path:/api/public/card/${uuid}/goal-values`, response, {
    name: "public-card-goal-source-results",
  });
}

export function setupPublicDocumentCardGoalSourceResultsEndpoint({
  cardId,
  response,
  uuid,
}: {
  cardId: CardId;
  response: MockResponse<GoalSourceResults | StatusCode>;
  uuid: string;
}) {
  fetchMock.get(
    `path:/api/public/document/${uuid}/card/${cardId}/goal-values`,
    response,
    { name: "public-document-card-goal-source-results" },
  );
}

export function setupEmbedCardGoalSourceResultsEndpoint({
  response,
  token,
}: {
  response: MockResponse<GoalSourceResults | StatusCode>;
  token: string;
}) {
  fetchMock.get(`path:/api/embed/card/${token}/goal-values`, response, {
    name: "embed-card-goal-source-results",
  });
}

export function setupEmbedDashcardGoalSourceResultsEndpoint({
  cardId,
  dashcardId,
  response,
  token,
}: {
  cardId: CardId;
  dashcardId: DashCardId;
  response: MockResponse<GoalSourceResults | StatusCode>;
  token: string;
}) {
  fetchMock.get(
    `path:/api/embed/dashboard/${token}/dashcard/${dashcardId}/card/${cardId}/goal-values`,
    response,
    { name: "embed-dashcard-goal-source-results" },
  );
}
