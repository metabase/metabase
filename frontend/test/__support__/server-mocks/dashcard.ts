import fetchMock from "fetch-mock";

import type { StoreDashcard } from "metabase/redux/store";
import type { DashboardId, Dataset } from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupDashcardQueryEndpoints(
  dashboardId: DashboardId,
  dashcard: StoreDashcard,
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
