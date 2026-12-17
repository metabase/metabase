import fs from "node:fs";
import path from "node:path";

import { parseYamlFile } from "../config/read-manifest";

const RESOURCE_FILE_EXTENSION = ".yaml";

/** The folder of an app's collection, "Data App: <slug>", as serialization names it. */
export const getResourcesFolderName = (appSlug: string) =>
  `data_app__${appSlug.replace(/-/g, "_")}`;

export const isResourceFile = (resourcesPath: string, file: string) =>
  file.startsWith(resourcesPath + path.sep) &&
  path.extname(file) === RESOURCE_FILE_EXTENSION;

const hasEntityId = (entity: unknown, entityId: string) =>
  typeof entity === "object" &&
  entity !== null &&
  "entity_id" in entity &&
  entity.entity_id === entityId;

/** The content of the YAML file under `resourcesPath` that has `entityId`. */
export const readRepositoryResource = (
  resourcesPath: string,
  entityId: string,
): unknown => {
  if (!fs.existsSync(resourcesPath)) {
    return undefined;
  }

  const files = fs
    .readdirSync(resourcesPath, { recursive: true, encoding: "utf8" })
    .map((file) => path.join(resourcesPath, file))
    .filter((file) => isResourceFile(resourcesPath, file));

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
