import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { Api } from "metabase/api";

import { httpActionApi } from "./http-action";
import { httpRequestApi } from "./http-request";

let activeStore: ReturnType<typeof getStore> | undefined;

describe("httpActionApi", () => {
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

  it("should list the actions of the HTTP type", async () => {
    fetchMock.get("path:/api/action", [{ id: 1, type: "http_action" }]);
    const store = createStore();

    const { data } = await store.dispatch(
      httpActionApi.endpoints.listHttpActions.initiate(),
    );

    expect(data?.map((action) => action.id)).toEqual([1]);
    const [call] = fetchMock.callHistory.calls("path:/api/action");
    expect(new URL(call.url).searchParams.get("type")).toBe("http_action");
  });

  it("should refetch an open HTTP action when a secret is written", async () => {
    fetchMock.get("path:/api/action/1", { id: 1, type: "http_action" });
    fetchMock.post("path:/api/ee/http-service/3/secret", { id: 5, name: "k" });
    const store = createStore();
    store.dispatch(
      httpActionApi.endpoints.getDataAppAction.initiate({ id: 1 }),
    );
    await waitFor(() =>
      expect(fetchMock.callHistory.calls("path:/api/action/1")).toHaveLength(1),
    );

    await store.dispatch(
      httpRequestApi.endpoints.createHttpRequestSecret.initiate({
        serviceId: 3,
        name: "k",
        value: "v",
        allowed_hosts: ["https://x.test"],
      }),
    );

    await waitFor(() =>
      expect(fetchMock.callHistory.calls("path:/api/action/1")).toHaveLength(2),
    );
  });
});
