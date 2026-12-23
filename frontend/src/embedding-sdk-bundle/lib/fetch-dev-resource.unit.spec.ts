import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";
import { Api } from "metabase/api";

import {
  fetchDevAction,
  fetchDevHttpAction,
  fetchDevQuery,
} from "./fetch-dev-resource";

const ENTITY_ID = "teamListQuestion00001";
const RESOURCE = `path:${DATA_APP_DEV_RESOURCE_PATH}/${ENTITY_ID}`;
const INSTANCE_QUERY = { database: 2, stages: [{ "source-table": 15 }] };

const REFERENCED_QUERY = {
  "lib/type": "mbql/query",
  database: "Warehouse",
  stages: [
    {
      "lib/type": "mbql.stage/mbql",
      "source-table": ["Warehouse", "public", "teams"],
    },
  ],
};

const QUESTION_FILE = {
  entity_id: ENTITY_ID,
  dataset_query: REFERENCED_QUERY,
};

const ACTION_FILE = {
  entity_id: ENTITY_ID,
  type: "implicit",
  implicit: [
    { kind: "row/create", table_id: ["Warehouse", "public", "teams"] },
  ],
  visualization_settings: { fields: { name: { id: "name", hidden: true } } },
};

const INSTANCE = "path:/api/dataset/instance";

const setup = (): SdkStore =>
  // `fetch-dev-resource` only touches `dispatch`, so the store needs none of
  // the SDK-only slices of `SdkStoreState`.
  getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]) as unknown as SdkStore;

const getInstanceRequests = () =>
  fetchMock.callHistory
    .calls(INSTANCE)
    .map(({ options }) => JSON.parse(String(options.body)));

describe("fetch-dev-resource", () => {
  beforeEach(() => {
    fetchMock.post(INSTANCE, { query: INSTANCE_QUERY });
  });

  afterEach(() => {
    fetchMock.removeRoutes().clearHistory();
  });

  it("returns a question's query with the ids of the instance", async () => {
    fetchMock.get(RESOURCE, { body: QUESTION_FILE });

    await expect(fetchDevQuery(setup(), ENTITY_ID)).resolves.toEqual(
      INSTANCE_QUERY,
    );
    expect(getInstanceRequests()).toEqual([{ query: REFERENCED_QUERY }]);
  });

  it("returns an action's kind and form settings, and the id of its table", async () => {
    fetchMock.get(RESOURCE, { body: ACTION_FILE });

    await expect(fetchDevAction(setup(), ENTITY_ID)).resolves.toEqual({
      kind: "row/create",
      table_id: 15,
      visualization_settings: {
        fields: { name: { id: "name", hidden: true } },
      },
    });
    expect(getInstanceRequests()).toEqual([{ query: REFERENCED_QUERY }]);
  });

  it("throws when the file is not a question", async () => {
    fetchMock.get(RESOURCE, { body: ACTION_FILE });

    await expect(fetchDevQuery(setup(), ENTITY_ID)).rejects.toThrow(
      `The file of ${ENTITY_ID} is not a question.`,
    );
  });

  it.each([
    { name: "a question", body: QUESTION_FILE },
    {
      name: "an unknown kind of action",
      body: { implicit: [{ kind: "row/upsert", table_id: ["a", "b", "c"] }] },
    },
    {
      name: "an action with no table",
      body: { implicit: [{ kind: "row/create" }] },
    },
    {
      name: "an action with form settings that are not an object",
      body: {
        implicit: [{ kind: "row/create", table_id: ["a", "b", "c"] }],
        visualization_settings: "x",
      },
    },
  ])("throws when the file is $name", async ({ body }) => {
    fetchMock.get(RESOURCE, { body });

    await expect(fetchDevAction(setup(), ENTITY_ID)).rejects.toThrow(
      `The file of ${ENTITY_ID} is not an implicit action.`,
    );
  });

  it("explains why the dev server could not read the file", async () => {
    fetchMock.get(RESOURCE, {
      status: 404,
      body: "No YAML file has the entity_id.",
    });

    await expect(fetchDevQuery(setup(), ENTITY_ID)).rejects.toThrow(
      "No YAML file has the entity_id.",
    );
  });

  it("rejects a refused file with the status and body Metabase would answer, as the API client's errors carry them", async () => {
    const body = {
      message: `The app neither holds nor lists ${ENTITY_ID}.`,
      "error-code": "not-allowed",
    };
    fetchMock.get(RESOURCE, { status: 403, body });

    await expect(fetchDevHttpAction(ENTITY_ID)).rejects.toMatchObject({
      status: 403,
      data: body,
      message: body.message,
    });
  });
});
