import fetchMock from "fetch-mock";

import type {
  Field,
  FieldId,
  FieldValue,
  GetFieldTableIdsResponse,
  GetFieldValuesResponse,
} from "metabase-types/api";
import { createMockFieldValues } from "metabase-types/api/mocks";

import { PERMISSION_ERROR } from "./constants";
import type { MockResponse } from "./types";

export function setupFieldEndpoints(field: Field) {
  fetchMock.get(`path:/api/field/${field.id}`, field);
  fetchMock.put(`path:/api/field/${field.id}`, field, {
    name: `field-${field.id}-put`,
  });
  fetchMock.post(
    `path:/api/field/${field.id}/rescan_values`,
    {},
    { name: `field-${field.id}-rescan-values` },
  );
  fetchMock.post(
    `path:/api/field/${field.id}/discard_values`,
    {},
    { name: `field-${field.id}-discard-values` },
  );
}

/**
 * Answers `GET /api/field/:id` with the field of that id in `fields`, and
 * other ids with a 404. Register it before `setupFieldEndpoints` to serve
 * other versions of the fields: fetch-mock answers with the first route that
 * matches.
 */
/**
 * Answers `POST /api/field/table-ids` with `response`.
 */
export function setupFieldTableIdsEndpoint(
  response: GetFieldTableIdsResponse,
  { delay }: { delay?: number } = {},
) {
  fetchMock.post("path:/api/field/table-ids", response, { delay });
}

export function setupGetFieldEndpoint(
  fieldId: FieldId,
  response: MockResponse<Field>,
  { once = false }: { once?: boolean } = {},
) {
  if (once) {
    fetchMock.getOnce(`path:/api/field/${fieldId}`, response);
  } else {
    fetchMock.get(`path:/api/field/${fieldId}`, response);
  }
}

export function setupGetFieldsEndpoint(fields: Field[]) {
  fetchMock.get(
    "express:/api/field/:id",
    (call) =>
      fields.find(({ id }) => String(id) === call.expressParams?.id) ?? 404,
    { name: "get-fields-by-id" },
  );
}

export function setupFieldValuesEndpoint(fieldValues: GetFieldValuesResponse) {
  fetchMock.get(`path:/api/field/${fieldValues.field_id}/values`, fieldValues);
  fetchMock.post(
    `path:/api/field/${fieldValues.field_id}/values`,
    async (call) => {
      const lastCall = fetchMock.callHistory.lastCall(call.url);
      return createMockFieldValues(await lastCall?.request?.json());
    },
  );
}

export function setupFieldValuesErrorEndpoint(fieldId: FieldId) {
  fetchMock.get(`path:/api/field/${fieldId}/values`, { status: 500 });
}

export function setupRemappedFieldValueEndpoint(
  fieldId: FieldId,
  remappedFieldId: FieldId,
  value: string,
  fieldValue: FieldValue,
) {
  fetchMock.get({
    url: `path:/api/field/${fieldId}/remapping/${remappedFieldId}`,
    query: { value },
    response: fieldValue,
  });
}

export function setupUnauthorizedFieldEndpoint(field: Field) {
  fetchMock.get(`path:/api/field/${field.id}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

export function setupUnauthorizedFieldValuesEndpoints(fieldId: FieldId) {
  fetchMock.get(`path:/api/field/${fieldId}/values`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

export function setupFieldsValuesEndpoints(
  fieldsValues: GetFieldValuesResponse[],
) {
  fieldsValues.forEach((fieldValues) => setupFieldValuesEndpoint(fieldValues));
}

export function setupFieldSearchValuesErrorEndpoint(
  fieldId: FieldId,
  searchFieldId: FieldId,
) {
  fetchMock.get(`path:/api/field/${fieldId}/search/${searchFieldId}`, {
    status: 500,
  });
}

export function setupFieldSearchValuesEndpoint(
  fieldId: FieldId,
  searchFieldId: FieldId,
  searchValue: string | undefined,
  result: FieldValue[] = [],
) {
  fetchMock.get({
    url: `path:/api/field/${fieldId}/search/${searchFieldId}`,
    query: {
      ...(searchValue !== undefined && { value: searchValue }),
      limit: 100, // corresponds to MAX_SEARCH_RESULTS in FieldValuesWidget
    },
    response: {
      body: result,
    },
  });
}
