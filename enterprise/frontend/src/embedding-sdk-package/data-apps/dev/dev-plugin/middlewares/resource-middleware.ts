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
  toInstanceQuery: ToInstanceQuery;
}

/**
 * Serves the questions and actions of the repository's YAML files to the preview, with the ids of the instance in
 * place of their references. The instance converts them for the API key, so only the preview page may ask.
 */
export const getResourceMiddleware =
  ({
    collectionsPath,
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
