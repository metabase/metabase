import fs from "node:fs";
import path from "node:path";

import { parseYamlFile } from "../config/read-manifest";

const RESOURCE_FILE_EXTENSION = ".yaml";

export const isResourceFile = (collectionsPath: string, file: string) =>
  file.startsWith(collectionsPath + path.sep) &&
  path.extname(file) === RESOURCE_FILE_EXTENSION;

const hasEntityId = (entity: unknown, entityId: string) =>
  typeof entity === "object" &&
  entity !== null &&
  "entity_id" in entity &&
  entity.entity_id === entityId;

/** The content of the YAML file under `collectionsPath` that has `entityId`. */
export const readRepositoryResource = (
  collectionsPath: string,
  entityId: string,
): unknown => {
  if (!fs.existsSync(collectionsPath)) {
    return undefined;
  }

  const files = fs
    .readdirSync(collectionsPath, { recursive: true, encoding: "utf8" })
    .map((file) => path.join(collectionsPath, file))
    .filter((file) => isResourceFile(collectionsPath, file));

  for (const file of files) {
    const contents = fs.readFileSync(file, "utf8");

    if (contents.includes(entityId)) {
      const entity = parseYamlFile(file, contents);

      if (hasEntityId(entity, entityId)) {
        return entity;
      }
    }
  }

  return undefined;
};
