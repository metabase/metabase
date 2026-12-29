import { waitFor } from "@testing-library/react";

import { getStore } from "__support__/entities-store";
import {
  setupGetDatabaseEndpoint,
  setupUpdateDatabaseEndpoint,
  setupUpdateDatabaseEndpointError,
} from "__support__/server-mocks";
import type { Database, DatabaseId } from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { Api } from "./api";
import { databaseApi } from "./database";

let activeStore: ReturnType<typeof getStore> | undefined;

type SetupOpts = {
  databaseId: DatabaseId;
  updateFails?: boolean;
};

async function setup({ databaseId, updateFails = false }: SetupOpts) {
  const database = createMockDatabase({
    id: databaseId,
    name: "Warehouse",
    details: { host: "host" },
    write_data_details: { host: "write-host" },
    settings: { "database-enable-actions": true },
  });
  // Its tags include the tag of its router database.
  const destinationDatabase = createMockDatabase({
    id: databaseId + 1,
    name: "Destination",
    router_database_id: databaseId,
  });

  setupGetDatabaseEndpoint(database);
  setupGetDatabaseEndpoint(destinationDatabase);
  if (updateFails) {
    setupUpdateDatabaseEndpointError(databaseId);
  } else {
    setupUpdateDatabaseEndpoint(database);
  }

  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
  activeStore = store;

  const loadDatabase = (id: DatabaseId): Promise<Database> =>
    store.dispatch(databaseApi.endpoints.getDatabase.initiate({ id })).unwrap();

  const cached = async () => ({
    database: await loadDatabase(databaseId),
    destinationDatabase: await loadDatabase(destinationDatabase.id),
  });

  await cached();

  const update = () =>
    store.dispatch(
      databaseApi.endpoints.updateDatabase.initiate({
        id: databaseId,
        name: "Renamed",
        details: { host: "new-host" },
        write_data_details: { host: "new-write-host" },
        settings: { "database-enable-workspaces": true },
      }),
    );

  return { cached, update };
}

describe("cached database", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
  });

  it("writes an update into the cached database before the request resolves", async () => {
    const { cached, update } = await setup({ databaseId: 10 });

    update();

    const { database, destinationDatabase } = await cached();
    expect(database.name).toBe("Renamed");
    expect(database.settings).toEqual({
      "database-enable-actions": true,
      "database-enable-workspaces": true,
    });
    expect(database.details).toEqual({ host: "new-host" });
    expect(database.write_data_details).toEqual({ host: "new-write-host" });
    expect(destinationDatabase.name).toBe("Destination");
  });

  it("rolls the write back when the request fails", async () => {
    const { cached, update } = await setup({
      databaseId: 20,
      updateFails: true,
    });

    update();
    expect((await cached()).database.name).toBe("Renamed");

    await waitFor(async () => {
      const { database } = await cached();
      expect(database.name).toBe("Warehouse");
      expect(database.details).toEqual({ host: "host" });
      expect(database.settings).toEqual({ "database-enable-actions": true });
    });
  });
});
