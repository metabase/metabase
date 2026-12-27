import fetchMock from "fetch-mock";

import type { TableRemapping, TableRemappingId } from "metabase-types/api";

export function setupListTableRemappingsEndpoint(remappings: TableRemapping[]) {
  fetchMock.get("path:/api/ee/table-remapping", remappings);
}

export function setupListTableRemappingsEndpointError() {
  fetchMock.get("path:/api/ee/table-remapping", 500);
}

export function setupDeleteTableRemappingEndpoint(id: TableRemappingId) {
  fetchMock.delete(`path:/api/ee/table-remapping/${id}`, 204);
}
