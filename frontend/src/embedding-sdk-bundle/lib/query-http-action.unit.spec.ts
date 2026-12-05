import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { Api } from "metabase/api";
import { defer } from "metabase/utils/promise";

import {
  getHttpActionReadSelector,
  queryHttpAction,
} from "./query-http-action";

const DEFINITION = {
  type: "http-action",
  entityId: "linearProjects0000001",
  cache: { ttlSeconds: 3600 },
} as const;

const EXECUTE_PATH = `path:/api/action/${DEFINITION.entityId}/execute`;

const CACHED_HEADERS = {
  "X-Metabase-Result-Age": "0",
  "X-Metabase-Result-TTL": "3600",
};

type ExecuteResponse = {
  status: number;
  body: Record<string, unknown> | string;
  headers?: Record<string, string>;
};

let activeStore: ReturnType<typeof getStore> | undefined;

function setup() {
  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
  activeStore = store;
  // The test store is built from the main-app `State`, so it does not carry the
  // SDK-only slices of `SdkStoreState`. The functions only touch `dispatch`,
  // `getState` and `subscribe`, and only the API slice of the state.
  return { store, sdkStore: store as unknown as SdkStore };
}

function getRequestBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(EXECUTE_PATH)
    .map((call) => JSON.parse(String(call.options.body)));
}

const getRequestCount = () => fetchMock.callHistory.calls(EXECUTE_PATH).length;

describe("queryHttpAction", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("runs the action by its entity id as a read, with fresh only when asked and no request id", async () => {
    fetchMock.post(EXECUTE_PATH, {
      status: 200,
      body: { nodes: [] },
      headers: CACHED_HEADERS,
    });
    const { sdkStore } = setup();

    await queryHttpAction(sdkStore)({
      definition: DEFINITION,
      parameters: { first: 50 },
    }).promise;
    await queryHttpAction(sdkStore)({
      definition: DEFINITION,
      parameters: { first: 50 },
      fresh: true,
    }).promise;

    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true, fresh: true },
    ]);
    expect(
      fetchMock.callHistory
        .calls(EXECUTE_PATH)
        .map((call) =>
          new Headers(call.options.headers).get("x-metabase-request-id"),
        ),
    ).toEqual([null, null]);
  });

  it("selects the result, and when its upstream answered on this clock", async () => {
    let answeredAt = 0;
    fetchMock.post(EXECUTE_PATH, () => {
      answeredAt = Date.now();
      return {
        status: 200,
        body: { nodes: [{ id: "p-1" }] },
        headers: { ...CACHED_HEADERS, "X-Metabase-Result-Age": "200" },
      };
    });
    const { sdkStore } = setup();
    const target = { definition: DEFINITION, parameters: { first: 50 } };
    const selectRead = getHttpActionReadSelector(target);

    await queryHttpAction(sdkStore)(target).promise;
    const receivedBy = Date.now();
    const snapshot = selectRead(sdkStore.getState());

    expect(snapshot).toEqual({
      data: {
        result: { nodes: [{ id: "p-1" }] },
        fetchedAt: expect.any(Number),
      },
      error: undefined,
      isFetching: false,
    });
    expect(snapshot.data?.fetchedAt).toBeGreaterThanOrEqual(
      answeredAt - 200_000,
    );
    expect(snapshot.data?.fetchedAt).toBeLessThanOrEqual(receivedBy - 200_000);
    expect(selectRead(sdkStore.getState())).toBe(snapshot);
  });

  it.each([
    { name: "an age without a TTL", headers: { "X-Metabase-Result-Age": "0" } },
    {
      name: "a TTL without an age",
      headers: { "X-Metabase-Result-TTL": "3600" },
    },
    { name: "neither header", headers: {} },
  ])("keeps nothing of a response with $name", async ({ headers }) => {
    fetchMock.post(EXECUTE_PATH, { status: 200, body: { nodes: [] }, headers });
    const { sdkStore } = setup();
    const target = { definition: DEFINITION, parameters: { first: 50 } };

    await queryHttpAction(sdkStore)(target).promise;
    await queryHttpAction(sdkStore)(target).promise;

    expect(getRequestCount()).toBe(2);
  });

  it.each([
    {
      name: "the schema's TTL when it is the smaller",
      ttlSeconds: 60,
      headers: CACHED_HEADERS,
      keptMs: 60_000,
    },
    {
      name: "the server's TTL from when its upstream answered, when it is the smaller",
      ttlSeconds: 3600,
      headers: {
        "X-Metabase-Result-Age": "20",
        "X-Metabase-Result-TTL": "120",
      },
      keptMs: 100_000,
    },
  ])("keeps a result for $name", async ({ ttlSeconds, headers, keptMs }) => {
    jest.useFakeTimers({ advanceTimers: true });
    fetchMock.post(EXECUTE_PATH, { status: 200, body: { nodes: [] }, headers });
    const { sdkStore } = setup();
    const read = () =>
      queryHttpAction(sdkStore)({
        definition: { ...DEFINITION, cache: { ttlSeconds } },
        parameters: { first: 50 },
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
    fetchMock.post(EXECUTE_PATH, {
      status: 200,
      body: "<html>not json</html>",
      headers: { ...CACHED_HEADERS, "Content-Type": "application/json" },
    });
    const { sdkStore } = setup();
    const target = { definition: DEFINITION, parameters: { first: 50 } };

    await queryHttpAction(sdkStore)(target).promise;

    expect(getHttpActionReadSelector(target)(sdkStore.getState())).toEqual({
      data: null,
      error: expect.any(Error),
      isFetching: false,
    });
    expect(consoleError).not.toHaveBeenCalled();
  });

  it("sends a fresh read once the read in flight settles", async () => {
    const firstPage = defer<ExecuteResponse>();
    const responses = [firstPage.promise, { status: 200, body: {} }];
    fetchMock.post(EXECUTE_PATH, () => responses.shift());
    const { sdkStore } = setup();
    const target = { definition: DEFINITION, parameters: { first: 50 } };

    const plain = queryHttpAction(sdkStore)(target);
    const fresh = queryHttpAction(sdkStore)({ ...target, fresh: true });
    firstPage.resolve({ status: 200, body: {}, headers: CACHED_HEADERS });
    await Promise.all([plain.promise, fresh.promise]);

    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true, fresh: true },
    ]);
  });

  it("sends no fresh read released while it waits", async () => {
    const firstPage = defer<ExecuteResponse>();
    fetchMock.post(EXECUTE_PATH, () => firstPage.promise);
    const { sdkStore } = setup();
    const target = { definition: DEFINITION, parameters: { first: 50 } };

    const plain = queryHttpAction(sdkStore)(target);
    const fresh = queryHttpAction(sdkStore)({ ...target, fresh: true });
    fresh.release();
    firstPage.resolve({ status: 200, body: {}, headers: CACHED_HEADERS });
    await Promise.all([plain.promise, fresh.promise]);

    expect(getRequestCount()).toBe(1);
  });

  it("shows an entity id that isn't one as an error, without a request", async () => {
    const { sdkStore } = setup();
    const target = {
      definition: { ...DEFINITION, entityId: "not an entity id" },
      parameters: { first: 50 },
    };

    await queryHttpAction(sdkStore)(target).promise;

    expect(getHttpActionReadSelector(target)(sdkStore.getState())).toEqual({
      data: null,
      error: new Error("Invalid action id: not an entity id"),
      isFetching: false,
    });
    expect(getRequestCount()).toBe(0);
  });

  it("holds its entry until release, and the entry goes 300 s later", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    fetchMock.post(EXECUTE_PATH, {
      status: 200,
      body: { nodes: [] },
      headers: CACHED_HEADERS,
    });
    const { store, sdkStore } = setup();
    const countEntries = () =>
      Object.keys(store.getState()[Api.reducerPath].queries).length;

    const { promise, release } = queryHttpAction(sdkStore)({
      definition: DEFINITION,
      parameters: { first: 50 },
    });
    await promise;
    jest.advanceTimersByTime(3_000_000);

    expect(countEntries()).toBe(1);

    release();
    jest.advanceTimersByTime(299_000);
    expect(countEntries()).toBe(1);

    jest.advanceTimersByTime(2_000);
    expect(countEntries()).toBe(0);
  });
});
