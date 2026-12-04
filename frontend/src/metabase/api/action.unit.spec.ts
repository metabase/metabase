import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { createMockQueryAction } from "metabase-types/api/mocks";

import { actionApi } from "./action";
import { Api } from "./api";
import { httpRequestApi } from "./http-request";

const ACTION = createMockQueryAction({ id: 1, name: "Old name" });

let activeStore: ReturnType<typeof getStore> | undefined;

async function setup() {
  fetchMock.get(`path:/api/action/${ACTION.id}`, ACTION);

  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
  activeStore = store;

  const getCachedAction = () =>
    actionApi.endpoints.getAction.select({ id: ACTION.id })(store.getState())
      .data;

  store.dispatch(actionApi.endpoints.getAction.initiate({ id: ACTION.id }));
  await waitFor(() => expect(getCachedAction()).toBeDefined());

  return { store, getCachedAction };
}

describe("actionApi cache updates", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    fetchMock.removeRoutes().clearHistory();
  });

  it("should apply an update to the cached action before the request finishes", async () => {
    const { store, getCachedAction } = await setup();
    fetchMock.put(`path:/api/action/${ACTION.id}`, new Promise(() => {}));

    store.dispatch(
      actionApi.endpoints.updateAction.initiate({
        id: ACTION.id,
        name: "New name",
      }),
    );

    await waitFor(() => expect(getCachedAction()?.name).toBe("New name"));
  });

  it("should revert the cached action when the update fails", async () => {
    const { store, getCachedAction } = await setup();
    fetchMock.put(`path:/api/action/${ACTION.id}`, 500);

    await store.dispatch(
      actionApi.endpoints.updateAction.initiate({
        id: ACTION.id,
        name: "New name",
      }),
    );

    expect(getCachedAction()?.name).toBe("Old name");
  });
});

describe("actionApi HTTP actions", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    fetchMock.removeRoutes().clearHistory();
  });

  it("should list the actions of both HTTP types", async () => {
    fetchMock.get("path:/api/action", (call) => {
      const type = new URL(call.url).searchParams.get("type");
      return [{ id: type === "http_action" ? 1 : 2, type }];
    });
    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    activeStore = store;

    const { data } = await store.dispatch(
      actionApi.endpoints.listHttpActions.initiate(),
    );

    expect(data?.map((action) => action.id)).toEqual([1, 2]);
  });

  it("should post a draft to the test endpoint", async () => {
    fetchMock.post("path:/api/action/test", {
      request: {
        method: "GET",
        url: "https://x.test",
        headers: {},
        body: null,
      },
    });
    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    activeStore = store;

    await store.dispatch(
      actionApi.endpoints.testAction.initiate({
        action: {
          type: "http_action",
          http_action: { request: { method: "GET", url: "https://x.test" } },
        },
        parameters: {},
      }),
    );

    expect(fetchMock.callHistory.lastCall()?.url).toContain("/api/action/test");
  });

  it("should refetch an open HTTP action when a secret is written", async () => {
    fetchMock.get("path:/api/action/1", { id: 1, type: "http_action" });
    fetchMock.post("path:/api/http-request/secret", { id: 5, name: "k" });
    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    activeStore = store;
    store.dispatch(actionApi.endpoints.getHttpAction.initiate({ id: 1 }));
    await waitFor(() =>
      expect(fetchMock.callHistory.calls("path:/api/action/1")).toHaveLength(1),
    );

    await store.dispatch(
      httpRequestApi.endpoints.createHttpRequestSecret.initiate({
        name: "k",
        value: "v",
        allowed_hosts: ["https://x.test"],
      }),
    );

    await waitFor(() =>
      expect(fetchMock.callHistory.calls("path:/api/action/1")).toHaveLength(2),
    );
  });

  it("should post a template draft to the resolve endpoint once for the same draft", async () => {
    const resolved = {
      http_action: {
        request: { method: "POST", url: "{{env.slack_api_url}}/x" },
      },
      env_defaults: { slack_api_url: "https://slack.com/api" },
    };
    fetchMock.post("path:/api/action/resolve", resolved);
    const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
      Api.middleware,
    ]);
    activeStore = store;
    const request = {
      action: {
        type: "http_action_provider",
        http_action_provider: { template: "slack/post_message" },
      },
    } as const;

    const { data } = await store.dispatch(
      actionApi.endpoints.resolveHttpAction.initiate(request),
    );
    await store.dispatch(
      actionApi.endpoints.resolveHttpAction.initiate(request),
    );

    expect(data).toEqual(resolved);
    const calls = fetchMock.callHistory.calls("path:/api/action/resolve");
    expect(calls).toHaveLength(1);
    expect(JSON.parse(String(calls[0].options.body))).toEqual(request);
  });
});
