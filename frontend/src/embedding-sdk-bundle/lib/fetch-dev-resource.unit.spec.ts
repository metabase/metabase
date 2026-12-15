import fetchMock from "fetch-mock";

import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";

import { fetchDevAction, fetchDevQuestion } from "./fetch-dev-resource";

const ENTITY_ID = "teamListQuestion00001";
const RESOURCE = `path:${DATA_APP_DEV_RESOURCE_PATH}`;
const QUERY = { database: 2, stages: [{ "source-table": 15 }] };

describe("fetch-dev-resource", () => {
  afterEach(() => {
    fetchMock.removeRoutes().clearHistory();
  });

  it("returns the query the dev server has for a question", async () => {
    fetchMock.get(
      RESOURCE,
      { query: QUERY },
      { query: { model: "card", entity_id: ENTITY_ID } },
    );

    await expect(fetchDevQuestion(ENTITY_ID)).resolves.toEqual({
      query: QUERY,
    });
  });

  it("returns the kind and table the dev server has for an action", async () => {
    fetchMock.get(
      RESOURCE,
      { kind: "row/create", table_id: 15 },
      { query: { model: "action", entity_id: ENTITY_ID } },
    );

    await expect(fetchDevAction(ENTITY_ID)).resolves.toEqual({
      kind: "row/create",
      table_id: 15,
    });
  });

  it("throws when the response has no query", async () => {
    fetchMock.get(RESOURCE, { query: { stages: [] } });

    await expect(fetchDevQuestion(ENTITY_ID)).rejects.toThrow(
      `The dev server returned no query for ${ENTITY_ID}.`,
    );
  });

  it.each([
    { name: "an unknown kind", body: { kind: "row/upsert", table_id: 15 } },
    { name: "no table", body: { kind: "row/create" } },
    {
      name: "form settings that are not an object",
      body: { kind: "row/create", table_id: 15, visualization_settings: "x" },
    },
  ])("throws when the response has $name", async ({ body }) => {
    fetchMock.get(RESOURCE, body);

    await expect(fetchDevAction(ENTITY_ID)).rejects.toThrow(
      `The dev server returned no action for ${ENTITY_ID}.`,
    );
  });

  it("explains why the dev server could not read the file", async () => {
    fetchMock.get(RESOURCE, {
      status: 500,
      body: "No YAML file has the entity_id.",
    });

    await expect(fetchDevQuestion(ENTITY_ID)).rejects.toThrow(
      "No YAML file has the entity_id.",
    );
  });
});
