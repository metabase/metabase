import fetchMock from "fetch-mock";

import type { TableRemapping, TableRemappingId } from "metabase-types/api";

export function setupListTableRemappingsEndpoint(remappings: TableRemapping[]) {
  fetchMock.get("path:/api/ee/table-remapping", remappings);
}

export function setupListTableRemappingsEndpointError() {
  fetchMock.get("path:/api/ee/table-remapping", 500);
}

export function setupCreateTableRemappingEndpoint(remapping: TableRemapping) {
  fetchMock.post("path:/api/ee/table-remapping", remapping);
}

export function setupCreateTableRemappingEndpointError(message: string) {
  fetchMock.post("path:/api/ee/table-remapping", {
    status: 400,
    body: message,
  });
}

export function setupDeleteTableRemappingEndpoint(id: TableRemappingId) {
  fetchMock.delete(`path:/api/ee/table-remapping/${id}`, 204);
}
