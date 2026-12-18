import fetchMock from "fetch-mock";

import type { HttpService } from "metabase-types/api";

/** `/api/ee/http-service`: the list answers `services`, and each service answers its `GET` with itself. */
export function setupHttpServicesEndpoints(services: HttpService[]) {
  fetchMock.get("path:/api/ee/http-service", services);
  services.forEach((service) => {
    fetchMock.get(`path:/api/ee/http-service/${service.id}`, service);
  });
}
