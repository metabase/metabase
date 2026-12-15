import fs from "node:fs";
import path from "node:path";

import { load as parseYaml } from "js-yaml";

type Entity = Record<string, unknown>;

export type ToInstanceQuery = (query: unknown) => Promise<Entity>;

type ReadResource = (
  entity: Entity,
  toInstanceQuery: ToInstanceQuery,
) => Promise<Entity>;

const ENTITY_FILE_EXTENSION = ".yaml";

const isEntity = (value: unknown): value is Entity =>
  typeof value === "object" && value !== null && !Array.isArray(value);

export const isEntityFile = (collectionsPath: string, file: string) =>
  file.startsWith(collectionsPath + path.sep) &&
  path.extname(file) === ENTITY_FILE_EXTENSION;

const listEntityFiles = (collectionsPath: string): string[] =>
  fs.existsSync(collectionsPath)
    ? fs
        .readdirSync(collectionsPath, { recursive: true, encoding: "utf8" })
        .map((file) => path.join(collectionsPath, file))
        .filter((file) => isEntityFile(collectionsPath, file))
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

const findEntity = (collectionsPath: string, entityId: string): Entity => {
  const entity = listEntityFiles(collectionsPath)
    .map((file) => ({ file, contents: fs.readFileSync(file, "utf8") }))
    .filter(({ contents }) => contents.includes(entityId))
    .map(({ file, contents }) => parseEntityFile(file, contents))
    .find(
      (parsed): parsed is Entity =>
        isEntity(parsed) && parsed.entity_id === entityId,
    );

  if (!entity) {
    throw new Error(
      `No YAML file in ${collectionsPath} has the entity_id ${entityId}.`,
    );
  }

  return entity;
};

const readQuestion: ReadResource = async (entity, toInstanceQuery) => {
  if (!isEntity(entity.dataset_query)) {
    throw new Error(`${entity.entity_id} is not a question.`);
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

const readAction: ReadResource = async (entity, toInstanceQuery) => {
  const implicit = firstEntity(entity.implicit);
  const tableReference: unknown = implicit?.table_id;

  if (!implicit || !Array.isArray(tableReference)) {
    throw new Error(`${entity.entity_id} is not an implicit action.`);
  }

  const tableQuery = await toInstanceQuery(toTableQuery(tableReference));

  return {
    kind: implicit.kind,
    table_id: firstEntity(tableQuery.stages)?.["source-table"],
  };
};

const RESOURCE_READERS: Partial<Record<string, ReadResource>> = {
  card: readQuestion,
  action: readAction,
};

type ReadRepositoryResourceOptions = {
  collectionsPath: string;
  model: string | null;
  entityId: string | null;
  toInstanceQuery: ToInstanceQuery;
};

export async function readRepositoryResource({
  collectionsPath,
  model,
  entityId,
  toInstanceQuery,
}: ReadRepositoryResourceOptions): Promise<Entity> {
  const readResource = RESOURCE_READERS[model ?? ""];

  if (!readResource || !entityId) {
    throw new Error(
      "The request needs a model, card or action, and an entity_id.",
    );
  }

  return readResource(findEntity(collectionsPath, entityId), toInstanceQuery);
}
