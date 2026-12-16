import fetchMock from "fetch-mock";

import type {
  DescribeActionFormResponse,
  TableActionId,
  TableDeleteRowsResponse,
  TableInsertRowsResponse,
  TableUpdateRowsResponse,
} from "metabase-enterprise/table-editing/api/types";

import type { MockResponse } from "./types";

const EXECUTE_FORM_PATH = "path:/api/ee/action-v2/execute-form";
const EXECUTE_BULK_PATH = "path:/api/ee/action-v2/execute-bulk";
const EXECUTE_BULK_ROUTE_NAME = "execute-bulk-table-action";

/** Answers `POST /api/ee/action-v2/execute-form` for `actionId` with `form`. */
export function setupDescribeTableActionFormEndpoint({
  actionId,
  form,
}: {
  actionId: TableActionId;
  form: DescribeActionFormResponse;
}) {
  fetchMock.post(EXECUTE_FORM_PATH, form, {
    body: { action: actionId },
    matchPartialBody: true,
    name: `describe-table-action-form-${actionId}`,
  });
}

/** Answers `POST /api/ee/action-v2/execute-bulk` for every table action. */
export function setupExecuteBulkTableActionEndpoint(
  response: MockResponse<
    TableInsertRowsResponse | TableUpdateRowsResponse | TableDeleteRowsResponse
  >,
) {
  fetchMock.removeRoute(EXECUTE_BULK_ROUTE_NAME);
  fetchMock.post(EXECUTE_BULK_PATH, response, {
    name: EXECUTE_BULK_ROUTE_NAME,
  });
}

/**
 * Fails `POST /api/ee/action-v2/execute-bulk` with `status` and `body`. It
 * replaces the route of `setupExecuteBulkTableActionEndpoint`, so a test can
 * call it after the setup.
 */
export function setupExecuteBulkTableActionErrorEndpoint({
  status,
  body,
}: {
  status: number;
  body: unknown;
}) {
  fetchMock.removeRoute(EXECUTE_BULK_ROUTE_NAME);
  fetchMock.post(
    EXECUTE_BULK_PATH,
    { status, body },
    { name: EXECUTE_BULK_ROUTE_NAME },
  );
}
