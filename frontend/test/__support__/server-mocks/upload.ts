import fetchMock from "fetch-mock";

import type { TableId } from "metabase-types/api";

/**
 * What a CSV upload endpoint answers: the id of the model as text, a failure
 * status with a body, or `throws` to make the request itself fail.
 */
type CsvUploadResponse =
  | string
  | { status: number; body: unknown }
  | { throws: unknown };

type CsvUploadOpts = {
  /** Milliseconds to wait before the answer. */
  delay?: number;
};

/** Answers `POST /api/upload/csv`, the upload of a CSV file as a new model. */
export function setupUploadCsvEndpoint(
  response: CsvUploadResponse,
  { delay }: CsvUploadOpts = {},
) {
  fetchMock.post("path:/api/upload/csv", response, {
    name: "upload-csv",
    ...(delay != null ? { delay } : {}),
  });
}

/**
 * Answers `POST /api/table/:tableId/append-csv` or
 * `POST /api/table/:tableId/replace-csv`, the upload of a CSV file into the
 * table of an existing model.
 */
export function setupTableCsvUploadEndpoint({
  tableId,
  action,
  response,
  delay,
}: {
  tableId: TableId;
  action: "append" | "replace";
  response: CsvUploadResponse;
} & CsvUploadOpts) {
  fetchMock.post(`path:/api/table/${tableId}/${action}-csv`, response, {
    name: `table-${tableId}-${action}-csv`,
    ...(delay != null ? { delay } : {}),
  });
}
