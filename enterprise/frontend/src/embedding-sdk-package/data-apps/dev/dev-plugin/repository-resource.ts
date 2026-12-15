import fs from "node:fs";
import path from "node:path";

import { load as parseYaml } from "js-yaml";

type Entity = Record<string, unknown>;

type EntityFile = { file: string; entity: Entity };

export type ToInstanceQuery = (query: unknown) => Promise<Entity>;

type ReadResource = (
  entityFile: EntityFile,
  toInstanceQuery: ToInstanceQuery,
) => Promise<Entity>;

const ENTITY_FILE_EXTENSION = ".yaml";

const DATA_APPS_DIRECTORY = "data_apps";

const isEntity = (value: unknown): value is Entity =>
  typeof value === "object" && value !== null && !Array.isArray(value);

export const isEntityFile = (collectionsPath: string, file: string) =>
  file.startsWith(collectionsPath + path.sep) &&
  path.extname(file) === ENTITY_FILE_EXTENSION;

const listEntityFiles = (folder: string): string[] =>
  fs.existsSync(folder)
    ? fs
        .readdirSync(folder, { recursive: true, encoding: "utf8" })
        .filter((file) => path.extname(file) === ENTITY_FILE_EXTENSION)
        .map((file) => path.join(folder, file))
    : [];

const parseEntityFile = (file: string, contents: string): unknown => {
  try {
    return parseYaml(contents);
  } catch (error) {
    throw new Error(
      `Could not parse ${file}: ${error instanceof Error ? error.message : String(error)}`,
    );
  }
};

const findEntity = (
  files: string[],
  entityId: string,
): EntityFile | undefined => {
  for (const file of files) {
    const contents = fs.readFileSync(file, "utf8");

    if (contents.includes(entityId)) {
      const entity = parseEntityFile(file, contents);

      if (isEntity(entity) && entity.entity_id === entityId) {
        return { file, entity };
      }
    }
  }

  return undefined;
};

const readQuestion: ReadResource = async (
  { file, entity },
  toInstanceQuery,
) => {
  if (!isEntity(entity.dataset_query)) {
    throw new Error(`${file} is not a question.`);
  }

  return { query: await toInstanceQuery(entity.dataset_query) };
};

const firstEntity = (value: unknown): Entity | undefined => {
  const first: unknown = Array.isArray(value) ? value[0] : undefined;

  return isEntity(first) ? first : undefined;
};

const toTableQuery = (tableReference: unknown[]) => ({
  "lib/type": "mbql/query",
  database: tableReference[0],
  stages: [{ "lib/type": "mbql.stage/mbql", "source-table": tableReference }],
});

const readAction: ReadResource = async ({ file, entity }, toInstanceQuery) => {
  const implicit = firstEntity(entity.implicit);
  const tableReference: unknown = implicit?.table_id;

  if (!implicit || !Array.isArray(tableReference)) {
    throw new Error(`${file} is not an implicit action.`);
  }

  const tableQuery = await toInstanceQuery(toTableQuery(tableReference));

  return {
    kind: implicit.kind,
    table_id: firstEntity(tableQuery.stages)?.["source-table"],
    ...(isEntity(entity.visualization_settings)
      ? { visualization_settings: entity.visualization_settings }
      : {}),
  };
};

type ReadRepositoryResourceOptions = {
  collectionsPath: string;
  /** The entity ID of the app's collection, the `collection` of its `data_app.yaml`. */
  appCollection: string | undefined;
  model: string | null;
  entityId: string | null;
  toInstanceQuery: ToInstanceQuery;
};

/**
 * The question or implicit action with `entityId` that the published app may run: one of the app's collection.
 */
export async function readRepositoryResource({
  collectionsPath,
  appCollection,
  model,
  entityId,
  toInstanceQuery,
}: ReadRepositoryResourceOptions): Promise<Entity> {
  if ((model !== "card" && model !== "action") || !entityId) {
    throw new Error(
      "The request needs a model, card or action, and an entity_id.",
    );
  }

  const dataAppsPath = path.join(collectionsPath, DATA_APPS_DIRECTORY);
  const found = findEntity(listEntityFiles(dataAppsPath), entityId);

  if (!found) {
    throw new Error(
      `No YAML file in ${dataAppsPath} has the entity_id ${entityId}.`,
    );
  }

  if (
    appCollection === undefined ||
    found.entity.collection_id !== appCollection
  ) {
    throw new Error(
      `${found.file} is not in the app's collection, the collection of data_app.yaml, so the published app can't run it.`,
    );
  }

  return model === "card"
    ? readQuestion(found, toInstanceQuery)
    : readAction(found, toInstanceQuery);
}
