import fetchMock from "fetch-mock";

import {
  type ReplaceModelWithTransformResponse,
  type ReplaceSourceRequest,
  type ReplaceSourceResponse,
  SOURCE_REPLACEMENT_ENTITY_TYPES,
  type SourceReplacementCheckInfo,
  type SourceReplacementEntityType,
  type SourceReplacementRun,
} from "metabase-types/api";

const CHECK_REPLACE_SOURCE_PATH =
  "path:/api/ee/replacement/check-replace-source";
const REPLACE_SOURCE_PATH = "path:/api/ee/replacement/replace-source";

export function setupListSourceReplacementRunsEndpoint(
  runs: SourceReplacementRun[],
) {
  fetchMock.get("path:/api/ee/replacement/runs", runs);
}

export function setupReplaceModelWithTransformEndpoint(
  response: ReplaceModelWithTransformResponse = { run_id: 1 },
) {
  fetchMock.post(
    "path:/api/ee/replacement/replace-model-with-transform",
    response,
  );
}

/**
 * Responds to `POST /api/ee/replacement/check-replace-source` with what
 * `getCheckInfo` returns for the request body, or with 404 when it returns
 * nothing. A body that is not a valid request gets a 400.
 */
export function setupCheckReplaceSourceEndpoint(
  getCheckInfo: (
    request: ReplaceSourceRequest,
  ) => SourceReplacementCheckInfo | undefined,
) {
  fetchMock.post(CHECK_REPLACE_SOURCE_PATH, (call) => {
    const request = parseReplaceSourceRequest(call.options.body);
    if (request == null) {
      return { status: 400 };
    }
    return getCheckInfo(request) ?? { status: 404 };
  });
}

export function setupReplaceSourceEndpoint(
  response: ReplaceSourceResponse = { run_id: 1 },
) {
  fetchMock.post(REPLACE_SOURCE_PATH, response);
}

export function getLastCheckReplaceSourceRequest() {
  return getLastReplaceSourceRequestTo(CHECK_REPLACE_SOURCE_PATH);
}

export function getLastReplaceSourceRequest() {
  return getLastReplaceSourceRequestTo(REPLACE_SOURCE_PATH);
}

function getLastReplaceSourceRequestTo(
  path: string,
): ReplaceSourceRequest | undefined {
  const call = fetchMock.callHistory.lastCall(path);
  return parseReplaceSourceRequest(call?.options.body);
}

function parseReplaceSourceRequest(
  body: unknown,
): ReplaceSourceRequest | undefined {
  if (typeof body !== "string") {
    return undefined;
  }
  const value: unknown = JSON.parse(body);
  if (!isRecord(value)) {
    return undefined;
  }
  const {
    source_entity_id,
    source_entity_type,
    target_entity_id,
    target_entity_type,
  } = value;
  if (
    typeof source_entity_id !== "number" ||
    !isEntityType(source_entity_type) ||
    typeof target_entity_id !== "number" ||
    !isEntityType(target_entity_type)
  ) {
    return undefined;
  }
  return {
    source_entity_id,
    source_entity_type,
    target_entity_id,
    target_entity_type,
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value != null && !Array.isArray(value);
}

function isEntityType(value: unknown): value is SourceReplacementEntityType {
  return SOURCE_REPLACEMENT_ENTITY_TYPES.some((type) => type === value);
}
