import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import {
  type ExecuteResponse,
  LINEAR_PROJECTS,
  LINEAR_PROJECTS_EXECUTE_PATH,
  cachedResult,
  getReadEntries,
  getRequestBodies,
  getRequestCount,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { Api } from "metabase/api";
import { defer } from "metabase/utils/promise";

import {
  getHttpActionReadSelector,
  queryHttpAction,
} from "./query-http-action";

const TARGET = { definition: LINEAR_PROJECTS, parameters: { first: 50 } };

let activeStore: ReturnType<typeof getStore> | undefined;

function setup() {
  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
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
    expect(
      fetchMock.callHistory
        .calls(LINEAR_PROJECTS_EXECUTE_PATH)
        .map((call) =>
          new Headers(call.options.headers).get("x-metabase-request-id"),
        ),
    ).toEqual([null, null]);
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

  it.each([
    {
      name: "the schema's TTL when it is the smaller",
      ttlSeconds: 60,
      response: cachedResult({ nodes: [] }, { ttl: 3600 }),
      keptMs: 60_000,
    },
    {
      name: "the server's TTL from when its upstream answered, when it is the smaller",
      ttlSeconds: 3600,
      response: cachedResult({ nodes: [] }, { age: 20, ttl: 120 }),
      keptMs: 100_000,
    },
  ])("keeps a result for $name", async ({ ttlSeconds, response, keptMs }) => {
    jest.useFakeTimers({ advanceTimers: true });
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, response);
    const store = setup();
    const read = () =>
      queryHttpAction(store)({
        ...TARGET,
        definition: { ...LINEAR_PROJECTS, cache: { ttlSeconds } },
      }).promise;

    await read();
    jest.advanceTimersByTime(keptMs - 1_000);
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

  it("sends no fresh read released while it waits", async () => {
    const firstPage = defer<ExecuteResponse>();
    fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, () => firstPage.promise);
    const store = setup();

    const plain = queryHttpAction(store)(TARGET);
    const fresh = queryHttpAction(store)({ ...TARGET, fresh: true });
    fresh.release();
    firstPage.resolve(cachedResult({}));
    await Promise.all([plain.promise, fresh.promise]);

    expect(getRequestCount()).toBe(1);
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
