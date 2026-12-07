import fetchMock from "fetch-mock";

import type {
  Dataset,
  Exploration,
  ExplorationDocument,
  ExplorationId,
  ExplorationPageId,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupExplorationEndpoint(exploration: Exploration) {
  fetchMock.get(`path:/api/exploration/${exploration.id}`, exploration, {
    name: `exploration-${exploration.id}-get`,
  });
}

/** Answers `GET /api/exploration/query/:id` for every query. */
export function setupExplorationQueryResultEndpoint(
  dataset: MockResponse<Dataset>,
) {
  fetchMock.get("express:/api/exploration/query/:id", dataset, {
    name: "exploration-query-result",
  });
}

/** Answers `PUT /api/exploration/pages/hidden` with `status` and no body. */
export function setupSetExplorationPagesHiddenEndpoint({
  status = 204,
}: { status?: number } = {}) {
  fetchMock.put("path:/api/exploration/pages/hidden", status, {
    name: "exploration-pages-hidden",
  });
}

/**
 * Answers `PUT /api/exploration/page/:id/starred` with `status` and no body.
 * Without `pageId`, answers for every page.
 */
export function setupSetExplorationPageStarredEndpoint({
  pageId,
  status = 204,
}: { pageId?: ExplorationPageId; status?: number } = {}) {
  fetchMock.put(
    pageId != null
      ? `path:/api/exploration/page/${pageId}/starred`
      : "express:/api/exploration/page/:id/starred",
    status,
    { name: `exploration-page-${pageId ?? "any"}-starred` },
  );
}

/**
 * Answers `POST /api/exploration/:explorationId/summary/append` with the
 * summary document.
 */
export function setupAppendChartToSummaryEndpoint(
  explorationId: ExplorationId,
  summary: ExplorationDocument,
) {
  fetchMock.post(
    `path:/api/exploration/${explorationId}/summary/append`,
    summary,
    { name: `exploration-${explorationId}-summary-append` },
  );
}
