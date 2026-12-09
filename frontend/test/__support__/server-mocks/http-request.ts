import fetchMock from "fetch-mock";

import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
  HttpServiceId,
} from "metabase-types/api";
import {
  createMockHttpRequestSecret,
  createMockHttpRequestVariable,
} from "metabase-types/api/mocks";

import { parseObjectRequestBody } from "./util";

type HttpRequestItems = {
  secret: HttpRequestSecret;
  variable: HttpRequestVariable;
};

const createStoredItem = {
  secret: createMockHttpRequestSecret,
  variable: createMockHttpRequestVariable,
};

/** `/api/ee/http-service`: the list answers `services`, and each service answers its `GET` with itself. */
export function setupHttpServicesEndpoints(services: HttpService[]) {
  fetchMock.get("path:/api/ee/http-service", services);
  services.forEach((service) => {
    fetchMock.get(`path:/api/ee/http-service/${service.id}`, service);
  });
}

/**
 * `/api/ee/http-service/:serviceId/:kind`: the list answers `items`, a `POST` answers with a stored item of the name
 * it's sent, and each stored item answers its `GET` and `PUT` with itself and its `DELETE` with 204. Their routes
 * are named `http-request-<kind>-post`, `http-request-<kind>-<id>-put` and `http-request-<kind>-<id>-delete`.
 */
export function setupHttpRequestItemsEndpoints<
  Kind extends keyof HttpRequestItems,
>(serviceId: HttpServiceId, kind: Kind, items: HttpRequestItems[Kind][]) {
  const url = `path:/api/ee/http-service/${serviceId}/${kind}`;
  fetchMock.get(url, items);
  fetchMock.post(
    url,
    (call) => {
      const { name } = parseObjectRequestBody(call);
      return createStoredItem[kind](typeof name === "string" ? { name } : {});
    },
    { name: `http-request-${kind}-post` },
  );
  items.forEach((item) => {
    if ("id" in item) {
      fetchMock.get(`${url}/${item.id}`, item);
      fetchMock.put(`${url}/${item.id}`, item, {
        name: `http-request-${kind}-${item.id}-put`,
      });
      fetchMock.delete(`${url}/${item.id}`, 204, {
        name: `http-request-${kind}-${item.id}-delete`,
      });
    }
  });
}
