import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import {
  setupHttpActionsEndpoints,
  setupRemoteSyncSettingsEndpoint,
} from "__support__/server-mocks";
import { Api } from "metabase/api";
import { createMockHttpAction } from "metabase-types/api/mocks";

import { httpActionApi } from "./http-action";
import { remoteSyncApi } from "./remote-sync";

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

  it("should refetch an open action when a remote-sync import may have changed it", async () => {
    setupHttpActionsEndpoints([createMockHttpAction({ id: 1 })]);
    setupRemoteSyncSettingsEndpoint();
    const store = createStore();
    const actionCalls = () => fetchMock.callHistory.calls("path:/api/action/1");
    store.dispatch(
      httpActionApi.endpoints.getDataAppAction.initiate({ id: 1 }),
    );
    await waitFor(() => expect(actionCalls()).toHaveLength(1));

    await store.dispatch(
      remoteSyncApi.endpoints.updateRemoteSyncSettings.initiate({
        "git-sync-branch": "main",
      }),
    );

    await waitFor(() => expect(actionCalls()).toHaveLength(2));
  });
});
