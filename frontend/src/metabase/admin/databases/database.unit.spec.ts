import type { Middleware } from "@reduxjs/toolkit";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import {
  parseRequestBody,
  setupUpdateDatabaseEndpoint,
} from "__support__/server-mocks";
import { Api, databaseApi } from "metabase/api";
import type { DatabaseSettings } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { updateDatabase } from "./database";

const setup = () => {
  const database = createMockDatabase();
  setupUpdateDatabaseEndpoint(database);

  let runningUpdates = 0;
  let maxRunningUpdates = 0;
  const countRunningUpdates: Middleware = () => (next) => (action) => {
    if (databaseApi.endpoints.updateDatabase.matchPending(action)) {
      runningUpdates++;
      maxRunningUpdates = Math.max(maxRunningUpdates, runningUpdates);
    } else if (
      databaseApi.endpoints.updateDatabase.matchFulfilled(action) ||
      databaseApi.endpoints.updateDatabase.matchRejected(action)
    ) {
      runningUpdates--;
    }
    return next(action);
  };
  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
    countRunningUpdates,
  ]);

  return { database, store, getMaxRunningUpdates: () => maxRunningUpdates };
};

describe("updateDatabase", () => {
  it("sends updates that start at the same time one after another", async () => {
    const { database, store, getMaxRunningUpdates } = setup();
    const settings: DatabaseSettings[] = [
      { "database-transform-table-remapping-schema": "mb__isolation__dev" },
      { "database-transform-table-remapping-enabled": true },
      { "database-transform-table-remapping-schema": "mb__isolation__prod" },
    ];

    await Promise.all(
      settings.map((settings) =>
        store.dispatch(updateDatabase({ ...database, settings })),
      ),
    );

    const calls = fetchMock.callHistory.calls(
      `path:/api/database/${database.id}`,
    );
    const bodies = calls.map(parseRequestBody);
    expect(bodies).toMatchObject(settings.map((settings) => ({ settings })));
    expect(getMaxRunningUpdates()).toBe(1);
  });
});
