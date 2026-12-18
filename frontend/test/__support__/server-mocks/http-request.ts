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

/** `GET /api/ee/http-service` answers `services`. */
export function setupHttpServicesEndpoints(services: HttpService[]) {
  fetchMock.get("path:/api/ee/http-service", services);
}

/** `GET /api/ee/http-service/:serviceId/:kind` answers `items`. */
export function setupHttpRequestItemsEndpoints<
  Kind extends keyof HttpRequestItems,
>(serviceId: HttpServiceId, kind: Kind, items: HttpRequestItems[Kind][]) {
  const url = `path:/api/ee/http-service/${serviceId}/${kind}`;
  fetchMock.get(url, items);
}
