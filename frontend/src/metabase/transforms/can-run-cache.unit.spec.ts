import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import {
  setupGetTransformEndpoint,
  setupUpdateDatabaseEndpoint,
} from "__support__/server-mocks";
import { databaseApi, transformApi } from "metabase/api";
import { Api } from "metabase/api/api";
import {
  createMockDatabase,
  createMockTransform,
} from "metabase-types/api/mocks";

const TRANSFORM_PATH = "path:/api/transform/1";

async function setup() {
  const database = createMockDatabase({ id: 1 });
  setupGetTransformEndpoint(createMockTransform({ id: 1 }));
  setupUpdateDatabaseEndpoint(database);

  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
  await store.dispatch(transformApi.endpoints.getTransform.initiate(1));
  expect(fetchMock.callHistory.calls(TRANSFORM_PATH)).toHaveLength(1);
  return { store, database };
}

describe("whether a transform can run", () => {
  it("is loaded again after the settings of a database change", async () => {
    const { store, database } = await setup();

    await store.dispatch(
      databaseApi.endpoints.updateDatabase.initiate({
        id: database.id,
        settings: { "database-transform-table-remapping-enabled": true },
      }),
    );

    await waitFor(() =>
      expect(fetchMock.callHistory.calls(TRANSFORM_PATH)).toHaveLength(2),
    );
  });
});
