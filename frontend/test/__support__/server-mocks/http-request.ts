import fetchMock from "fetch-mock";

import type { HttpRequestEnv, HttpRequestSecret } from "metabase-types/api";
import {
  createMockHttpRequestEnv,
  createMockHttpRequestSecret,
} from "metabase-types/api/mocks";
import { isObject } from "metabase-types/guards";

type HttpRequestItems = {
  secret: HttpRequestSecret;
  env: HttpRequestEnv;
};

const createStoredItem = {
  secret: createMockHttpRequestSecret,
  env: createMockHttpRequestEnv,
};

/**
 * `/api/ee/http-request/:kind`: the list answers `items`, a `POST` answers with a stored item of the name it's sent,
 * and each stored item answers its `PUT` with itself and its `DELETE` with 204. Their routes are named
 * `http-request-<kind>-post`, `http-request-<kind>-<id>-put` and `http-request-<kind>-<id>-delete`.
 */
export function setupHttpRequestItemsEndpoints<
  Kind extends keyof HttpRequestItems,
>(kind: Kind, items: HttpRequestItems[Kind][]) {
  const url = `path:/api/ee/http-request/${kind}`;
  fetchMock.get(url, items);
  fetchMock.post(
    url,
    (call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      return createStoredItem[kind](
        isObject(body) && typeof body.name === "string"
          ? { name: body.name }
          : {},
      );
    },
    { name: `http-request-${kind}-post` },
  );
  items.forEach((item) => {
    if (item.set) {
      fetchMock.put(`${url}/${item.id}`, item, {
        name: `http-request-${kind}-${item.id}-put`,
      });
      fetchMock.delete(`${url}/${item.id}`, 204, {
        name: `http-request-${kind}-${item.id}-delete`,
      });
    }
  });
}
