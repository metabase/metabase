import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import {
  setupHttpActionsEndpoints,
  setupHttpRequestItemsEndpoints,
} from "__support__/server-mocks";
import { Api, actionApi } from "metabase/api";
import { createMockHttpAction } from "metabase-types/api/mocks";

import { httpRequestApi } from "./http-request";

type Store = ReturnType<typeof getStore>;

let activeStore: Store | undefined;

describe("httpRequestApi", () => {
  function createStore() {
    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    activeStore = store;
    return store;
  }

  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
  });

  it.each([
    {
      kind: "secret",
      write: (store: Store) =>
        store.dispatch(
          httpRequestApi.endpoints.createHttpRequestSecret.initiate({
            serviceId: 1,
            name: "crm_api_token",
            value: "token",
            allowed_hosts: ["https://crm.acme.com"],
          }),
        ),
    },
    {
      kind: "variable",
      write: (store: Store) =>
        store.dispatch(
          httpRequestApi.endpoints.createHttpRequestVariable.initiate({
            serviceId: 1,
            name: "crm_base_url",
            value: "https://crm.acme.com",
          }),
        ),
    },
  ])(
    "refetches an open action when a $kind is written, which can change its status",
    async ({ write }) => {
      setupHttpActionsEndpoints([createMockHttpAction({ id: 1 })]);
      setupHttpRequestItemsEndpoints(1, "secret", []);
      setupHttpRequestItemsEndpoints(1, "variable", []);
      const store = createStore();
      const actionCalls = () =>
        fetchMock.callHistory.calls("path:/api/action/1");
      store.dispatch(actionApi.endpoints.getAction.initiate({ id: 1 }));
      await waitFor(() => expect(actionCalls()).toHaveLength(1));

      await write(store);

      await waitFor(() => expect(actionCalls()).toHaveLength(2));
    },
  );
});
