import type { Connect } from "vite";

import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";

import { readRepositoryResource } from "../repository-resource";

const RESOURCE_URL = new RegExp(
  `^${DATA_APP_DEV_RESOURCE_PATH}/([\\w-]+)(?:\\?|$)`,
);

/** The actions the app's preview may run: those its collection holds, and those it lists. */
export type ResourceScope = {
  collection?: string;
  allowedActionIds: string[];
};

const isModel = (resource: object, model: string) =>
  "serdes/meta" in resource &&
  Array.isArray(resource["serdes/meta"]) &&
  resource["serdes/meta"].some(
    (entry: unknown) =>
      typeof entry === "object" &&
      entry !== null &&
      "model" in entry &&
      entry.model === model,
  );

const isInScope = (
  resource: unknown,
  entityId: string,
  { collection, allowedActionIds }: ResourceScope,
) =>
  typeof resource === "object" &&
  resource !== null &&
  (!isModel(resource, "Action") ||
    (collection !== undefined &&
      "collection_id" in resource &&
      resource.collection_id === collection) ||
    allowedActionIds.includes(entityId));

/**
 * Serves the content of the YAML files under the repository's `collections/`
 * as JSON, each by its entity ID, but an action that the app neither holds nor
 * lists, as `getScope` reads them from its manifest.
 */
export const getResourceMiddleware =
  (
    collectionsPath: string,
    getScope: () => ResourceScope,
  ): Connect.NextHandleFunction =>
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
      const resource = readRepositoryResource(collectionsPath, entityId);

      if (resource === undefined) {
        respond(
          404,
          "text/plain",
          `No YAML file in ${collectionsPath} has the entity_id ${entityId}.`,
        );
      } else if (!isInScope(resource, entityId, getScope())) {
        // As Metabase refuses a data app's call of an action it doesn't list.
        respond(
          403,
          "application/json",
          JSON.stringify({
            message: `The app neither holds nor lists ${entityId}.`,
            "error-code": "not-allowed",
          }),
        );
      } else {
        respond(200, "application/json", JSON.stringify(resource));
      }
    } catch (error) {
      respond(
        500,
        "text/plain",
        error instanceof Error ? error.message : String(error),
      );
    }
  };
