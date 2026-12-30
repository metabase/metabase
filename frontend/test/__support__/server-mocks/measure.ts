import fetchMock from "fetch-mock";

import type { BaseEntityId, Measure, MeasureId } from "metabase-types/api";
import { createMockMeasure } from "metabase-types/api/mocks";

import { PERMISSION_ERROR } from "./constants";

export function setupMeasureEndpoint(measure: Measure) {
  fetchMock.get(`path:/api/measure/${measure.id}`, measure);
}

export function setupMeasureByEntityIdEndpoint(
  entityId: BaseEntityId,
  measure: Measure,
) {
  fetchMock.get(`path:/api/measure/${entityId}`, measure);
}

export function setupUpdateMeasureEndpoint(measure: Measure) {
  fetchMock.put(`path:/api/measure/${measure.id}`, measure);
}

export function setupForbiddenMeasureEndpoint(measureId: MeasureId) {
  fetchMock.get(`path:/api/measure/${measureId}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

export function setupMeasuresEndpoints(measures: Measure[]) {
  fetchMock.post("path:/api/measure", async (call) => {
    const measure = await fetchMock.callHistory
      .lastCall(call.url)
      ?.request?.json();
    return createMockMeasure(measure);
  });
  fetchMock.get("path:/api/measure", measures);
  measures.forEach((measure) => setupMeasureEndpoint(measure));
}
