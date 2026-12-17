import type { Connect } from "vite";

import { DATA_APP_DEV_RESOURCES_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";

import { readRepositoryResource } from "../repository-resource";

const RESOURCE_URL = new RegExp(
  `^${DATA_APP_DEV_RESOURCES_PATH}/([\\w-]+)\\.yaml(?:\\?|$)`,
);

/** Serves the YAML files of the app's collection, each by its entity ID. */
export const getResourceMiddleware =
  (resourcesPath: string): Connect.NextHandleFunction =>
  (req, res, next) => {
    const entityId = req.url?.match(RESOURCE_URL)?.[1];

    if (entityId === undefined) {
      next();

      return;
    }

    const respond = (status: number, contentType: string, body: string) => {
      res.statusCode = status;
      res.setHeader("Content-Type", contentType);
      res.setHeader("Cache-Control", "no-store");
      res.end(body);
    };

    try {
      const contents = readRepositoryResource(resourcesPath, entityId);

      if (contents === undefined) {
        respond(
          404,
          "text/plain",
          `No YAML file in ${resourcesPath} has the entity_id ${entityId}.`,
        );
      } else {
        respond(200, "application/yaml", contents);
      }
    } catch (error) {
      respond(
        500,
        "text/plain",
        error instanceof Error ? error.message : String(error),
      );
    }
  };
