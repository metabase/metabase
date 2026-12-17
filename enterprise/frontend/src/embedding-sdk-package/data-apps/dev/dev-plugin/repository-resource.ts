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

const hasEntityId = (file: string, contents: string, entityId: string) => {
  if (!contents.includes(entityId)) {
    return false;
  }

  const entity = parseYamlFile(file, contents);

  return (
    typeof entity === "object" &&
    entity !== null &&
    "entity_id" in entity &&
    entity.entity_id === entityId
  );
};

/** The text of the YAML file under `resourcesPath` that has `entityId`. */
export const readRepositoryResource = (
  resourcesPath: string,
  entityId: string,
): string | undefined => {
  if (!fs.existsSync(resourcesPath)) {
    return undefined;
  }

  const files = fs
    .readdirSync(resourcesPath, { recursive: true, encoding: "utf8" })
    .map((file) => path.join(resourcesPath, file))
    .filter((file) => isResourceFile(resourcesPath, file));

  for (const file of files) {
    const contents = fs.readFileSync(file, "utf8");

    if (hasEntityId(file, contents, entityId)) {
      return contents;
    }
  }

  return undefined;
};
