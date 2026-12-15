import type { Connect } from "vite";

import {
  DATA_APP_DEV_RESOURCE_ENTITY_ID_PARAM,
  DATA_APP_DEV_RESOURCE_MODEL_PARAM,
  DATA_APP_DEV_RESOURCE_PATH,
} from "embedding-sdk-shared/constants/data-app-dev-resource";

import { mayRelay } from "../../config/dev-instance-relay";
import {
  type ToInstanceQuery,
  readRepositoryResource,
} from "../repository-resource";

export interface ResourceMiddlewareOptions {
  collectionsPath: string;
  getAppCollection: () => string | undefined;
  toInstanceQuery: ToInstanceQuery;
}

/**
 * Serves a question's query, with the instance's ids, or an implicit action's kind, table id and form settings, read
 * from the repository's YAML files. It calls the instance with the API key, so it answers only the requests `mayRelay`
 * takes.
 */
export const getResourceMiddleware =
  ({
    collectionsPath,
    getAppCollection,
    toInstanceQuery,
  }: ResourceMiddlewareOptions): Connect.NextHandleFunction =>
  async (req, res, next) => {
    const [pathname, query] = (req.url ?? "").split("?");

    if (pathname !== DATA_APP_DEV_RESOURCE_PATH || !mayRelay(req)) {
      next();

      return;
    }

    const params = new URLSearchParams(query);

    try {
      const resource = await readRepositoryResource({
        collectionsPath,
        appCollection: getAppCollection(),
        model: params.get(DATA_APP_DEV_RESOURCE_MODEL_PARAM),
        entityId: params.get(DATA_APP_DEV_RESOURCE_ENTITY_ID_PARAM),
        toInstanceQuery,
      });

      res.setHeader("Content-Type", "application/json");
      res.setHeader("Cache-Control", "no-store");
      res.end(JSON.stringify(resource));
    } catch (error) {
      res.statusCode = 500;
      res.setHeader("Content-Type", "text/plain");
      res.end(error instanceof Error ? error.message : String(error));
    }
  };
