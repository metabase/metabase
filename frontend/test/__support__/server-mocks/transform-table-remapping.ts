import fetchMock from "fetch-mock";

import type {
  TransformTableRemapping,
  TransformTableRemappingId,
} from "metabase-types/api";

export function setupListTransformTableRemappingsEndpoint(
  remappings: TransformTableRemapping[],
) {
  fetchMock.get("path:/api/ee/transform-table-remapping", remappings, {
    name: "transform-table-remappings",
  });
}

export function setupListTransformTableRemappingsEndpointError() {
  fetchMock.get("path:/api/ee/transform-table-remapping", 500);
}

export function setupDeleteTransformTableRemappingEndpoint(
  id: TransformTableRemappingId,
) {
  fetchMock.delete(`path:/api/ee/transform-table-remapping/${id}`, 204);
}

export function setupDeleteTransformTableRemappingEndpointError(
  id: TransformTableRemappingId,
) {
  fetchMock.delete(`path:/api/ee/transform-table-remapping/${id}`, {
    status: 404,
    body: "Not found.",
  });
}
