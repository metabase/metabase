import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { isEntityFile, readRepositoryResource } from "./repository-resource";

const QUESTION_ENTITY_ID = "teamListQuestion00001";
const ACTION_ENTITY_ID = "addTeamAction00000001";
const TABLE_REFERENCE = ["Warehouse", "public", "teams"];

const APP_COLLECTION = "teamListCollection001";
const APP_FOLDER = "data_apps/data_app__team_list";

const QUESTION_YAML = `
name: Team list
entity_id: ${QUESTION_ENTITY_ID}
collection_id: ${APP_COLLECTION}
dataset_query:
  database: Warehouse
  stages:
  - source-table: [Warehouse, public, teams]
    lib/type: mbql.stage/mbql
  lib/type: mbql/query
`;

const ACTION_YAML = `
name: Add team
entity_id: ${ACTION_ENTITY_ID}
type: implicit
implicit:
- kind: row/create
  table_id: [Warehouse, public, teams]
`;

const APP_ACTION_YAML = `collection_id: ${APP_COLLECTION}\n${ACTION_YAML}`;

const inOtherCollection = (yaml: string) =>
  yaml.replace(APP_COLLECTION, "otherAppCollection001");

const EXTERNAL_QUESTION_QUERY = {
  database: "Warehouse",
  stages: [{ "source-table": TABLE_REFERENCE, "lib/type": "mbql.stage/mbql" }],
  "lib/type": "mbql/query",
};

const INSTANCE_QUERY = {
  database: 2,
  stages: [{ "source-table": 15, "lib/type": "mbql.stage/mbql" }],
  "lib/type": "mbql/query",
};

type SetupOpts = {
  files?: Record<string, string>;
  appCollection?: string | null;
  model: string | null;
  entityId: string | null;
};

let collectionsPath: string;

const setup = ({
  files = {},
  appCollection = APP_COLLECTION,
  model,
  entityId,
}: SetupOpts) => {
  Object.entries(files).forEach(([file, contents]) => {
    const filePath = path.join(collectionsPath, file);

    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    fs.writeFileSync(filePath, contents);
  });

  const toInstanceQuery = jest.fn(async (_query: unknown) => INSTANCE_QUERY);
  const resource = readRepositoryResource({
    collectionsPath,
    appCollection: appCollection ?? undefined,
    model,
    entityId,
    toInstanceQuery,
  });

  return { resource, toInstanceQuery };
};

describe("readRepositoryResource", () => {
  beforeEach(() => {
    collectionsPath = path.join(
      fs.mkdtempSync(path.join(os.tmpdir(), "data-app-repository-")),
      "collections",
    );
  });

  afterEach(() => {
    fs.rmSync(path.dirname(collectionsPath), { recursive: true });
  });

  it.each([`${APP_FOLDER}/team_list.yaml`, "data_apps/sales/team_list.yaml"])(
    "returns the query of a question of the app's collection, in %s, as the instance converts it",
    async (file) => {
      const { resource, toInstanceQuery } = setup({
        files: {
          [`${APP_FOLDER}/add_team.yaml`]: APP_ACTION_YAML,
          [file]: QUESTION_YAML,
        },
        model: "card",
        entityId: QUESTION_ENTITY_ID,
      });

      await expect(resource).resolves.toEqual({ query: INSTANCE_QUERY });
      expect(toInstanceQuery.mock.calls).toEqual([[EXTERNAL_QUESTION_QUERY]]);
    },
  );

  it("returns the kind and table id of an action of the app's collection", async () => {
    const { resource, toInstanceQuery } = setup({
      files: { [`${APP_FOLDER}/add_team.yaml`]: APP_ACTION_YAML },
      model: "action",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).resolves.toEqual({
      kind: "row/create",
      table_id: 15,
    });
    expect(toInstanceQuery.mock.calls).toEqual([
      [
        {
          "lib/type": "mbql/query",
          database: "Warehouse",
          stages: [
            {
              "lib/type": "mbql.stage/mbql",
              "source-table": TABLE_REFERENCE,
            },
          ],
        },
      ],
    ]);
  });

  it("returns the form settings of an action, its visualization_settings, with its kind and table id", async () => {
    const { resource } = setup({
      files: {
        [`${APP_FOLDER}/add_team.yaml`]: `${APP_ACTION_YAML}visualization_settings:
  fields:
    id:
      id: id
      hidden: true
    name:
      id: name
      hidden: false
      defaultValue: New team
`,
      },
      model: "action",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).resolves.toEqual({
      kind: "row/create",
      table_id: 15,
      visualization_settings: {
        fields: {
          id: { id: "id", hidden: true },
          name: { id: "name", hidden: false, defaultValue: "New team" },
        },
      },
    });
  });

  it("leaves out visualization_settings that are not an object", async () => {
    const { resource } = setup({
      files: {
        [`${APP_FOLDER}/add_team.yaml`]: `${APP_ACTION_YAML}visualization_settings: null\n`,
      },
      model: "action",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).resolves.toEqual({
      kind: "row/create",
      table_id: 15,
    });
  });

  it.each([
    {
      where: "another app's collection",
      file: "data_apps/data_app__other/team_list.yaml",
      yaml: inOtherCollection(QUESTION_YAML),
      appCollection: APP_COLLECTION,
    },
    {
      where: "an app whose data_app.yaml names no collection",
      file: `${APP_FOLDER}/team_list.yaml`,
      yaml: QUESTION_YAML,
      appCollection: null,
    },
  ])(
    "refuses a question of $where, which the published app can't run",
    async ({ file, yaml, appCollection }) => {
      const { resource } = setup({
        files: { [file]: yaml },
        appCollection,
        model: "card",
        entityId: QUESTION_ENTITY_ID,
      });

      await expect(resource).rejects.toThrow(
        `${path.join(collectionsPath, file)} is not in the app's collection, the collection of data_app.yaml, so the published app can't run it.`,
      );
    },
  );

  it("refuses an action of another app's collection, which the published app can't run", async () => {
    const file = "data_apps/data_app__other/add_team.yaml";
    const { resource } = setup({
      files: { [file]: inOtherCollection(APP_ACTION_YAML) },
      model: "action",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `${path.join(collectionsPath, file)} is not in the app's collection, the collection of data_app.yaml, so the published app can't run it.`,
    );
  });

  it("refuses an action of a data actions collection, which the published app can't run", async () => {
    const { resource } = setup({
      files: {
        "data_actions/teams/add_team.yaml": `collection_id: teamsActionsCollection\n${ACTION_YAML}`,
      },
      model: "action",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `No YAML file in ${path.join(collectionsPath, "data_apps")} has the entity_id ${ACTION_ENTITY_ID}.`,
    );
  });

  it.each([
    { where: "a collection outside the apps", file: "main/team_list.yaml" },
    { where: "a file that is not YAML", file: `${APP_FOLDER}/team_list.txt` },
  ])("does not look for a question in $where", async ({ file }) => {
    const { resource } = setup({
      files: { [file]: QUESTION_YAML },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `No YAML file in ${path.join(collectionsPath, "data_apps")} has the entity_id ${QUESTION_ENTITY_ID}.`,
    );
  });

  it("refuses an entity ID when the repository has no collections", async () => {
    const { resource } = setup({ model: "card", entityId: QUESTION_ENTITY_ID });

    await expect(resource).rejects.toThrow("No YAML file in");
  });

  it("refuses a file that only mentions the entity ID", async () => {
    const { resource } = setup({
      files: {
        [`${APP_FOLDER}/dashboard.yaml`]: `entity_id: teamsDashboard0000001\ncard_id: ${QUESTION_ENTITY_ID}\n`,
      },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow("No YAML file");
  });

  it("explains a file with the entity ID that is not valid YAML", async () => {
    const file = `${APP_FOLDER}/team_list.yaml`;
    const { resource } = setup({
      files: { [file]: `entity_id: ${QUESTION_ENTITY_ID}\ndataset_query: [\n` },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `Could not parse ${path.join(collectionsPath, file)}: `,
    );
  });

  it("refuses an action asked for as a question", async () => {
    const file = `${APP_FOLDER}/add_team.yaml`;
    const { resource } = setup({
      files: { [file]: APP_ACTION_YAML },
      model: "card",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `${path.join(collectionsPath, file)} is not a question.`,
    );
  });

  it("refuses a question asked for as an action", async () => {
    const file = `${APP_FOLDER}/team_list.yaml`;
    const { resource } = setup({
      files: { [file]: QUESTION_YAML },
      model: "action",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `${path.join(collectionsPath, file)} is not an implicit action.`,
    );
  });

  it.each([
    { model: "dashboard", entityId: QUESTION_ENTITY_ID },
    { model: "constructor", entityId: QUESTION_ENTITY_ID },
    { model: null, entityId: QUESTION_ENTITY_ID },
    { model: "card", entityId: null },
  ])(
    "refuses a request for model $model and entity ID $entityId",
    async ({ model, entityId }) => {
      const { resource } = setup({ model, entityId });

      await expect(resource).rejects.toThrow(
        "The request needs a model, card or action, and an entity_id.",
      );
    },
  );
});

describe("isEntityFile", () => {
  it.each([
    {
      file: "/repo/collections/data_apps/teams/team_list.yaml",
      expected: true,
    },
    { file: "/repo/collections/readme.md", expected: false },
    { file: "/repo/collections-old/team_list.yaml", expected: false },
    { file: "/repo/data_apps/teams/data_app.yaml", expected: false },
  ])("is $expected for $file", ({ file, expected }) => {
    expect(isEntityFile("/repo/collections", file)).toBe(expected);
  });
});
