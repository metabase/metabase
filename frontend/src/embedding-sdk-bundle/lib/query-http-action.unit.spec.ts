import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { getRouteRequestBodies } from "__support__/server-mocks";
import { createMockApiState, seedCurrentUserApiState } from "__support__/state";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import {
  type ExecuteResponse,
  LINEAR_PROJECTS,
  LINEAR_PROJECTS_EXECUTE_PATH,
  RUN_PATH,
  cachedResult,
  getReadEntries,
  getRequestBodies,
  getRequestCount,
  getRequestIds,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { Api } from "metabase/api";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { defer } from "metabase/utils/promise";
import { createMockUser } from "metabase-types/api/mocks";

import {
  getHttpActionPagesSelector,
  getHttpActionReadSelector,
  queryHttpAction,
  queryHttpActionPages,
} from "./query-http-action";

const TARGET = { definition: LINEAR_PROJECTS, parameters: { first: 50 } };

let activeStore: ReturnType<typeof getStore> | undefined;

type SetupOpts = {
  isAdmin?: boolean;
};

function setup({ isAdmin = false }: SetupOpts = {}) {
  const store = getStore(
    { [Api.reducerPath]: Api.reducer },
    {
      [Api.reducerPath]: seedCurrentUserApiState(
        createMockApiState(),
        createMockUser({ is_superuser: isAdmin }),
      ),
    },
    [Api.middleware],
  );
  activeStore = store;
  // The test store is built from the main-app `State`, so it does not carry the
  // SDK-only slices of `SdkStoreState`. The functions only touch `dispatch`,
  // `getState` and `subscribe`, and only the API slice of the state.
  return store as unknown as SdkStore;
}

describe("queryHttpAction", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("runs the action by its entity id as a read, with fresh only when asked and no request id", async () => {
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, cachedResult({ nodes: [] }));
    const store = setup();

    await queryHttpAction(store)(TARGET).promise;
    await queryHttpAction(store)({ ...TARGET, fresh: true }).promise;

    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true, fresh: true },
    ]);
    expect(getRequestIds(LINEAR_PROJECTS_EXECUTE_PATH)).toEqual([null, null]);
  });

  it("selects the result, and when its upstream answered on this clock", async () => {
    let answeredAt = 0;
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, () => {
      answeredAt = Date.now();
      return cachedResult({ nodes: [{ id: "p-1" }] }, { age: 200 });
    });
    const store = setup();
    const selectRead = getHttpActionReadSelector(TARGET);

    await queryHttpAction(store)(TARGET).promise;
    const receivedBy = Date.now();
    const snapshot = selectRead(store.getState());

    expect(snapshot).toEqual({
      data: {
        result: { nodes: [{ id: "p-1" }] },
        fetchedAt: expect.any(Number),
        ttlSeconds: 300,
      },
      error: undefined,
      isFetching: false,
    });
    expect(snapshot.data?.fetchedAt).toBeGreaterThanOrEqual(
      answeredAt - 200_000,
    );
    expect(snapshot.data?.fetchedAt).toBeLessThanOrEqual(receivedBy - 200_000);
    expect(selectRead(store.getState())).toBe(snapshot);
  });

  it.each([
    { name: "an age without a TTL", headers: { "X-Metabase-Result-Age": "0" } },
    {
      name: "a TTL without an age",
      headers: { "X-Metabase-Result-TTL": "3600" },
    },
    { name: "neither header", headers: {} },
  ])("keeps nothing of a response with $name", async ({ headers }) => {
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, {
      status: 200,
      body: { nodes: [] },
      headers,
    });
    const store = setup();

    await queryHttpAction(store)(TARGET).promise;
    await queryHttpAction(store)(TARGET).promise;

    expect(getRequestCount()).toBe(2);
  });

  it("keeps a result for the server's TTL from when its upstream answered", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    fetchMock.post(
      LINEAR_PROJECTS_EXECUTE_PATH,
      cachedResult({ nodes: [] }, { age: 20, ttl: 120 }),
    );
    const store = setup();
    const read = () => queryHttpAction(store)(TARGET).promise;

    await read();
    jest.advanceTimersByTime(99_000);
    await read();
    expect(getRequestCount()).toBe(1);

    jest.advanceTimersByTime(2_000);
    await read();
    expect(getRequestCount()).toBe(2);
  });

  it("shows a body that isn't JSON as the read's error", async () => {
    const consoleError = jest.spyOn(console, "error");
    const response = cachedResult({});
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, {
      ...response,
      body: "<html>not json</html>",
      headers: { ...response.headers, "Content-Type": "application/json" },
    });
    const store = setup();

    await queryHttpAction(store)(TARGET).promise;

    expect(getHttpActionReadSelector(TARGET)(store.getState())).toEqual({
      data: null,
      error: expect.any(Error),
      isFetching: false,
    });
    expect(consoleError).not.toHaveBeenCalled();
  });

  it("sends a fresh read once the read in flight settles", async () => {
    const firstPage = defer<ExecuteResponse>();
    const responses = [firstPage.promise, { status: 200, body: {} }];
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, () => responses.shift());
    const store = setup();

    const plain = queryHttpAction(store)(TARGET);
    const fresh = queryHttpAction(store)({ ...TARGET, fresh: true });
    firstPage.resolve(cachedResult({}));
    await Promise.all([plain.promise, fresh.promise]);

    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true, fresh: true },
    ]);
  });

  it("holds its entry until release, and the entry goes 300 s later", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, cachedResult({ nodes: [] }));
    const store = setup();

    const { promise, release } = queryHttpAction(store)(TARGET);
    await promise;
    jest.advanceTimersByTime(3_000_000);

    expect(getReadEntries(store)).toHaveLength(1);

    release();
    jest.advanceTimersByTime(299_000);
    expect(getReadEntries(store)).toHaveLength(1);

    jest.advanceTimersByTime(2_000);
    expect(getReadEntries(store)).toHaveLength(0);
  });
});

describe("an HTTP action's read in the dev preview", () => {
  const PAGES_TARGET = {
    ...TARGET,
    listId: "list-1",
    getNextParams: () => null,
  };

  beforeEach(() => {
    EMBEDDING_SDK_CONFIG.isDataApp = true;
    EMBEDDING_SDK_CONFIG.isDataAppDev = true;
  });

  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    EMBEDDING_SDK_CONFIG.isDataApp = false;
    EMBEDDING_SDK_CONFIG.isDataAppDev = false;
    jest.restoreAllMocks();
  });

  it("runs an admin's read of the definition itself, as a read, and keeps no result", async () => {
    fetchMock.post(RUN_PATH, { status: 200, body: { status: "active" } });
    const store = setup({ isAdmin: true });

    await queryHttpAction(store)(TARGET).promise;
    await queryHttpAction(store)(TARGET).promise;

    const runBody = {
      definition: LINEAR_PROJECTS,
      parameters: { first: 50 },
      read: true,
    };
    expect(getRouteRequestBodies(RUN_PATH)).toEqual([runBody, runBody]);
    expect(getRequestCount()).toBe(0);
    expect(getHttpActionReadSelector(TARGET)(store.getState()).data).toEqual({
      result: { status: "active" },
      fetchedAt: expect.any(Number),
      ttlSeconds: 0,
    });
  });

  it("reads an admin's first page of a list from the definition itself", async () => {
    fetchMock.post(RUN_PATH, { status: 200, body: { end_cursor: "c-1" } });
    const store = setup({ isAdmin: true });

    await queryHttpActionPages(store)(PAGES_TARGET).promise;

    expect(getRouteRequestBodies(RUN_PATH)).toEqual([
      { definition: LINEAR_PROJECTS, parameters: { first: 50 }, read: true },
    ]);
    expect(getRequestCount()).toBe(0);
    expect(
      getHttpActionPagesSelector(PAGES_TARGET)(store.getState()).data?.pages,
    ).toEqual([
      {
        result: { end_cursor: "c-1" },
        fetchedAt: expect.any(Number),
        ttlSeconds: 0,
      },
    ]);
  });

  it("reads nothing for a user who isn't an admin, with an empty result, and says so once", async () => {
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => undefined);
    const store = setup({ isAdmin: false });

    await queryHttpAction(store)(TARGET).promise;
    await queryHttpActionPages(store)(PAGES_TARGET).promise;

    expect(fetchMock.callHistory.calls()).toHaveLength(0);
    expect(
      getHttpActionReadSelector(TARGET)(store.getState()).data?.result,
    ).toEqual({});
    expect(
      getHttpActionPagesSelector(PAGES_TARGET)(store.getState()).data?.pages,
    ).toEqual([{ result: {}, fetchedAt: expect.any(Number), ttlSeconds: 0 }]);
    expect(consoleError).toHaveBeenCalledTimes(1);
    expect(consoleError).toHaveBeenCalledWith(
      "HTTP actions don't run in the preview of a user who isn't an admin: they return no result here and run once the app is imported.",
    );
  });
});
