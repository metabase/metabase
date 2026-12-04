import fetchMock, { type CallLog } from "fetch-mock";

import type { StoreDashcard } from "metabase/redux/store";
import type {
  CardId,
  DashCardId,
  DashboardId,
  Dataset,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupDashcardQueryEndpoints(
  dashboardId: DashboardId,
  dashcard: Pick<StoreDashcard, "id" | "card_id">,
  // A promise holds the response until the test resolves it
  dataset: MockResponse<Dataset> | Promise<Dataset>,
  { delay }: { delay?: number } = {},
) {
  fetchMock.post(
    `path:/api/dashboard/${dashboardId}/dashcard/${dashcard.id}/card/${dashcard.card_id}/query`,
    dataset,
    { delay },
  );
}

type DashcardQueryRequest = {
  dashcardId: DashCardId;
  cardId: CardId;
  body: unknown;
};

/**
 * Answers the query of every dashcard of the dashboard with the dataset, or
 * the status code, that `getResponse` returns for the request.
 */
export function setupDashcardQueriesEndpoint(
  dashboardId: DashboardId,
  getResponse: (request: DashcardQueryRequest) => Dataset | number,
) {
  const routeName = `dashboard-${dashboardId}-dashcard-queries`;
  fetchMock.post(
    `express:/api/dashboard/${dashboardId}/dashcard/:dashcardId/card/:cardId/query`,
    (call) =>
      getResponse({
        dashcardId: Number(call.expressParams?.dashcardId),
        cardId: Number(call.expressParams?.cardId),
        body: parseOptionalBody(call),
      }),
    { name: routeName },
  );

  return {
    /** The dashcard queries, in the order they arrived. */
    getRequests: () =>
      fetchMock.callHistory.calls(routeName).map((call) => ({
        pathname: new URL(call.url).pathname,
        body: parseOptionalBody(call),
      })),
  };
}

function parseOptionalBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body ?? "{}"));
}

export function setupDashcardQueryErrorEndpoint(
  dashboardId: DashboardId,
  dashcard: StoreDashcard,
  {
    status = 500,
    message = "some error",
  }: { status?: number; message?: string } = {},
) {
  fetchMock.post(
    `path:/api/dashboard/${dashboardId}/dashcard/${dashcard.id}/card/${dashcard.card_id}/query`,
    { status, body: { cause: message, data: {}, message } },
  );
}
