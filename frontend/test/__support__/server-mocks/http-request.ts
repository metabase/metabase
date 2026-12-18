import fetchMock from "fetch-mock";

import type { HttpService } from "metabase-types/api";

/** `GET /api/ee/http-service` answers `services`. */
export function setupHttpServicesEndpoints(services: HttpService[]) {
  fetchMock.get("path:/api/ee/http-service", services);
}
