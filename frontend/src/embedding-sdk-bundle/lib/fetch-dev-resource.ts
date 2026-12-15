import {
  DATA_APP_DEV_RESOURCE_ENTITY_ID_PARAM,
  DATA_APP_DEV_RESOURCE_MODEL_PARAM,
  DATA_APP_DEV_RESOURCE_PATH,
} from "embedding-sdk-shared/constants/data-app-dev-resource";
import type {
  ActionFormSettings,
  DatasetQuery,
  ImplicitActionKind,
  TableId,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

type DevResourceModel = "card" | "action";

type DevQuestion = {
  query: DatasetQuery;
};

export type DevAction = {
  kind: ImplicitActionKind;
  table_id: TableId;
  visualization_settings?: ActionFormSettings;
};

const IMPLICIT_ACTION_KINDS: readonly ImplicitActionKind[] = [
  "row/create",
  "row/update",
  "row/delete",
];

const isDevQuestion = (resource: unknown): resource is DevQuestion =>
  isObject(resource) &&
  isObject(resource.query) &&
  typeof resource.query.database === "number";

const isDevAction = (resource: unknown): resource is DevAction =>
  isObject(resource) &&
  IMPLICIT_ACTION_KINDS.some((kind) => kind === resource.kind) &&
  typeof resource.table_id === "number" &&
  (resource.visualization_settings === undefined ||
    isObject(resource.visualization_settings));

async function fetchDevResource(
  model: DevResourceModel,
  entityId: string,
): Promise<unknown> {
  const params = new URLSearchParams({
    [DATA_APP_DEV_RESOURCE_MODEL_PARAM]: model,
    [DATA_APP_DEV_RESOURCE_ENTITY_ID_PARAM]: entityId,
  });
  const response = await fetch(`${DATA_APP_DEV_RESOURCE_PATH}?${params}`);

  if (!response.ok) {
    throw new Error(await response.text());
  }

  return response.json();
}

export async function fetchDevQuestion(entityId: string): Promise<DevQuestion> {
  const resource = await fetchDevResource("card", entityId);

  if (!isDevQuestion(resource)) {
    throw new Error(`The dev server returned no query for ${entityId}.`);
  }

  return resource;
}

export async function fetchDevAction(entityId: string): Promise<DevAction> {
  const resource = await fetchDevResource("action", entityId);

  if (!isDevAction(resource)) {
    throw new Error(`The dev server returned no action for ${entityId}.`);
  }

  return resource;
}
