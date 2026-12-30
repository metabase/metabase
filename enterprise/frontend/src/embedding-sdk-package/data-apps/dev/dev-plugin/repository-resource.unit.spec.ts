import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { isResourceFile, readRepositoryResource } from "./repository-resource";

const ENTITY_ID = "teamListQuestion00001";
const QUESTION_YAML = `name: Team list\nentity_id: ${ENTITY_ID}\n`;

describe("repository-resource", () => {
  let repositoryPath: string;

  const writeFiles = (files: Record<string, string>) => {
    for (const [file, contents] of Object.entries(files)) {
      const filePath = path.join(repositoryPath, file);
      fs.mkdirSync(path.dirname(filePath), { recursive: true });
      fs.writeFileSync(filePath, contents);
    }
  };

  const readResource = () =>
    readRepositoryResource(path.join(repositoryPath, "collections"), ENTITY_ID);

  beforeEach(() => {
    repositoryPath = fs.mkdtempSync(
      path.join(os.tmpdir(), "data-app-repository-"),
    );
  });

  afterEach(() => {
    fs.rmSync(repositoryPath, { recursive: true });
  });

  it("finds a file by its entity ID in any collection", () => {
    writeFiles({
      "collections/data_apps/data_app__teams/add_team.yaml":
        "entity_id: addTeamAction00000001\n",
      "collections/main/lists/team_list.yaml": QUESTION_YAML,
    });

    expect(readResource()).toEqual({
      name: "Team list",
      entity_id: ENTITY_ID,
    });
  });

  it("does not take a file that only refers to the entity ID", () => {
    writeFiles({
      "collections/main/add_team.yaml": `model_id: ${ENTITY_ID}\n`,
    });

    expect(readResource()).toBeUndefined();
  });

  it("does not read the files outside of collections", () => {
    writeFiles({ "transforms/team_list.yaml": QUESTION_YAML });

    expect(readResource()).toBeUndefined();
  });

  it("names the file that is not valid YAML", () => {
    writeFiles({
      "collections/main/team_list.yaml": `${QUESTION_YAML}name: [\n`,
    });

    expect(readResource).toThrow(/Could not parse .*team_list\.yaml/);
  });

  it.each([
    { file: "/repo/collections/main/team_list.yaml", expected: true },
    { file: "/repo/collections/main/notes.md", expected: false },
    { file: "/repo/collections_2/team_list.yaml", expected: false },
  ])("tells whether $file is a resource: $expected", (testCase) => {
    expect(isResourceFile("/repo/collections", testCase.file)).toBe(
      testCase.expected,
    );
  });
});
