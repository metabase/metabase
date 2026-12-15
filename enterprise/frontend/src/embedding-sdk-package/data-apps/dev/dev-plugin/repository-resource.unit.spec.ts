import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { isEntityFile, readRepositoryResource } from "./repository-resource";

const QUESTION_ENTITY_ID = "teamListQuestion00001";
const ACTION_ENTITY_ID = "addTeamAction00000001";
const TABLE_REFERENCE = ["Warehouse", "public", "teams"];

const QUESTION_YAML = `
name: Team list
entity_id: ${QUESTION_ENTITY_ID}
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
  model: string | null;
  entityId: string | null;
};

let collectionsPath: string;

const setup = ({ files = {}, model, entityId }: SetupOpts) => {
  Object.entries(files).forEach(([file, contents]) => {
    const filePath = path.join(collectionsPath, file);

    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    fs.writeFileSync(filePath, contents);
  });

  const toInstanceQuery = jest.fn(async (_query: unknown) => INSTANCE_QUERY);
  const resource = readRepositoryResource({
    collectionsPath,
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

  it("returns the query of a question's file as the instance converts it", async () => {
    const { resource, toInstanceQuery } = setup({
      files: {
        "data_apps/teams/add_team.yaml": ACTION_YAML,
        "data_apps/teams/team_list.yaml": QUESTION_YAML,
      },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).resolves.toEqual({ query: INSTANCE_QUERY });
    expect(toInstanceQuery.mock.calls).toEqual([[EXTERNAL_QUESTION_QUERY]]);
  });

  it("returns the kind of an action's file and the id the instance has for its table", async () => {
    const { resource, toInstanceQuery } = setup({
      files: { "data_apps/teams/add_team.yaml": ACTION_YAML },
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
            { "lib/type": "mbql.stage/mbql", "source-table": TABLE_REFERENCE },
          ],
        },
      ],
    ]);
  });

  it("refuses an entity ID that only a file other than YAML has", async () => {
    const { resource } = setup({
      files: { "data_apps/teams/team_list.txt": QUESTION_YAML },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `No YAML file in ${collectionsPath} has the entity_id ${QUESTION_ENTITY_ID}.`,
    );
  });

  it("refuses an entity ID when the repository has no collections", async () => {
    const { resource } = setup({ model: "card", entityId: QUESTION_ENTITY_ID });

    await expect(resource).rejects.toThrow(
      `No YAML file in ${collectionsPath} has the entity_id ${QUESTION_ENTITY_ID}.`,
    );
  });

  it("refuses a file that only mentions the entity ID", async () => {
    const { resource } = setup({
      files: {
        "data_apps/teams/dashboard.yaml": `entity_id: teamsDashboard0000001\ncard_id: ${QUESTION_ENTITY_ID}\n`,
      },
      model: "card",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow("No YAML file");
  });

  it("explains a file with the entity ID that is not valid YAML", async () => {
    const file = "data_apps/teams/team_list.yaml";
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
    const { resource } = setup({
      files: { "data_apps/teams/add_team.yaml": ACTION_YAML },
      model: "card",
      entityId: ACTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `${ACTION_ENTITY_ID} is not a question.`,
    );
  });

  it("refuses a question asked for as an action", async () => {
    const { resource } = setup({
      files: { "data_apps/teams/team_list.yaml": QUESTION_YAML },
      model: "action",
      entityId: QUESTION_ENTITY_ID,
    });

    await expect(resource).rejects.toThrow(
      `${QUESTION_ENTITY_ID} is not an implicit action.`,
    );
  });

  it.each([
    { model: "dashboard", entityId: QUESTION_ENTITY_ID },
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
