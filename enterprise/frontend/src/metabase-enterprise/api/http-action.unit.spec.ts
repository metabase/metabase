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

  it("should list the actions of both HTTP types", async () => {
    fetchMock.get("path:/api/action", (call) => {
      const type = new URL(call.url).searchParams.get("type");
      return [{ id: type === "http_action" ? 1 : 2, type }];
    });
    const store = createStore();

    const { data } = await store.dispatch(
      httpActionApi.endpoints.listHttpActions.initiate(),
    );

    expect(data?.map((action) => action.id)).toEqual([1, 2]);
  });

  it("should refetch an open HTTP action when a secret is written", async () => {
    fetchMock.get("path:/api/action/1", { id: 1, type: "http_action" });
    fetchMock.post("path:/api/ee/http-request/secret", { id: 5, name: "k" });
    const store = createStore();
    store.dispatch(httpActionApi.endpoints.getHttpAction.initiate({ id: 1 }));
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

  it("should clear an HTTP action's cache and put the time it answers into the open action", async () => {
    const invalidatedAt = "2026-12-03T10:00:00Z";
    fetchMock.get("path:/api/action/1", {
      id: 1,
      type: "http_action",
      cache_invalidated_at: null,
    });
    fetchMock.post("path:/api/ee/http-action/1/cache/invalidate", {
      cache_invalidated_at: invalidatedAt,
    });
    const store = createStore();
    const getCachedAction = () =>
      httpActionApi.endpoints.getHttpAction.select({ id: 1 })(store.getState())
        .data;
    store.dispatch(httpActionApi.endpoints.getHttpAction.initiate({ id: 1 }));
    await waitFor(() => expect(getCachedAction()).toBeDefined());

    const { data } = await store.dispatch(
      httpActionApi.endpoints.invalidateHttpActionCache.initiate({ id: 1 }),
    );

    expect(data).toEqual({ cache_invalidated_at: invalidatedAt });
    expect(
      fetchMock.callHistory.calls(
        "path:/api/ee/http-action/1/cache/invalidate",
      ),
    ).toHaveLength(1);
    await waitFor(() =>
      expect(getCachedAction()?.cache_invalidated_at).toBe(invalidatedAt),
    );
  });

  it("should post a template draft to the resolve endpoint once for the same draft", async () => {
    const resolved = {
      http_action: {
        request: { method: "POST", url: "{{env.slack_api_url}}/x" },
      },
      env_defaults: { slack_api_url: "https://slack.com/api" },
    };
    fetchMock.post("path:/api/ee/http-action/resolve", resolved);
    const store = createStore();
    const request = {
      action: {
        type: "http_action_provider",
        http_action_provider: { template: "slack/post_message" },
      },
    } as const;

    const { data } = await store.dispatch(
      httpActionApi.endpoints.resolveHttpAction.initiate(request),
    );
    await store.dispatch(
      httpActionApi.endpoints.resolveHttpAction.initiate(request),
    );

    expect(data).toEqual(resolved);
    const calls = fetchMock.callHistory.calls(
      "path:/api/ee/http-action/resolve",
    );
    expect(calls).toHaveLength(1);
    expect(JSON.parse(String(calls[0].options.body))).toEqual(request);
  });
});
