import fetchMock from "fetch-mock";

import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
  HttpServiceId,
} from "metabase-types/api";

type HttpRequestItems = {
  secret: HttpRequestSecret;
  variable: HttpRequestVariable;
};

/** `/api/ee/http-service`: the list answers `services`, and each service answers its `GET` with itself. */
export function setupHttpServicesEndpoints(services: HttpService[]) {
  fetchMock.get("path:/api/ee/http-service", services);
  services.forEach((service) => {
    fetchMock.get(`path:/api/ee/http-service/${service.id}`, service);
  });
}

/**
 * `/api/ee/http-service/:serviceId/:kind`: the list answers `items`, and each stored item answers its `DELETE` with 204,
 * at the route named `http-request-<kind>-<id>-delete`.
 */
export function setupHttpRequestItemsEndpoints<
  Kind extends keyof HttpRequestItems,
>(serviceId: HttpServiceId, kind: Kind, items: HttpRequestItems[Kind][]) {
  const url = `path:/api/ee/http-service/${serviceId}/${kind}`;
  fetchMock.get(url, items);
  items.forEach((item) => {
    if ("id" in item) {
      fetchMock.delete(`${url}/${item.id}`, 204, {
        name: `http-request-${kind}-${item.id}-delete`,
      });
    }
  });
}
