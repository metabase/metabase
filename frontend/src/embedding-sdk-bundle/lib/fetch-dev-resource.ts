import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";
import { datasetApi } from "metabase/api";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import type {
  ActionFormSettings,
  DatasetQuery,
  ExternalDatasetQuery,
  GetInstanceQueryResponse,
  HttpActionFileAction,
  ImplicitActionKind,
  TableId,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

export type DevAction = {
  kind: ImplicitActionKind;
  table_id: TableId;
  visualization_settings?: ActionFormSettings;
};

type QuestionFile = {
  dataset_query: ExternalDatasetQuery;
};

type ImplicitAction = {
  kind: ImplicitActionKind;
  table_id: unknown[];
};

type ImplicitActionFile = {
  implicit: [ImplicitAction];
  visualization_settings?: ActionFormSettings;
};

const IMPLICIT_ACTION_KINDS: readonly ImplicitActionKind[] = [
  "row/create",
  "row/update",
  "row/delete",
];

type HttpActionFile = HttpActionFileAction & {
  collection_id?: unknown;
  "serdes/meta"?: unknown;
};

const isHttpActionFile = (file: unknown): file is HttpActionFile =>
  isObject(file) &&
  file.type === "http_action" &&
  typeof file.name === "string" &&
  isObject(file.http_action);

const isQuestionFile = (file: unknown): file is QuestionFile =>
  isObject(file) && isObject(file.dataset_query);

const isImplicitAction = (action: unknown): action is ImplicitAction =>
  isObject(action) &&
  IMPLICIT_ACTION_KINDS.some((kind) => kind === action.kind) &&
  Array.isArray(action.table_id);

const isImplicitActionFile = (file: unknown): file is ImplicitActionFile =>
  isObject(file) &&
  Array.isArray(file.implicit) &&
  isImplicitAction(file.implicit[0]) &&
  (file.visualization_settings === undefined ||
    isObject(file.visualization_settings));

/**
 * The dev server's refusal of a file, with its status and its body as the API
 * client's errors carry Metabase's, so that the hooks read it as they read
 * Metabase's refusal of the same call.
 */
class DevResourceError extends Error {
  constructor(
    readonly status: number,
    readonly data: unknown,
  ) {
    super(
      isObject(data) && typeof data.message === "string"
        ? data.message
        : String(data),
    );
  }
}

const parseBody = (text: string): unknown => {
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
};

async function fetchDevFile(entityId: string): Promise<unknown> {
  const response = await fetch(`${DATA_APP_DEV_RESOURCE_PATH}/${entityId}`);

  if (!response.ok) {
    throw new DevResourceError(
      response.status,
      parseBody(await response.text()),
    );
  }

  return response.json();
}

async function toInstanceQuery(
  store: SdkStore,
  query: ExternalDatasetQuery,
): Promise<DatasetQuery> {
  const response: unknown = await runRtkEndpoint(
    { query },
    store.dispatch,
    datasetApi.endpoints.getInstanceQuery,
    { forceRefetch: false },
  );

  // `runRtkEndpoint` drops the result type of the endpoint.
  return (response as GetInstanceQueryResponse).query;
}

/** The id of the table of `reference`, which the instance gives in a query of it. */
async function toInstanceTableId(
  store: SdkStore,
  reference: unknown[],
): Promise<TableId> {
  const query: unknown = await toInstanceQuery(store, {
    "lib/type": "mbql/query",
    database: reference[0],
    stages: [{ "lib/type": "mbql.stage/mbql", "source-table": reference }],
  });
  const stage: unknown =
    isObject(query) && Array.isArray(query.stages)
      ? query.stages[0]
      : undefined;
  const tableId = isObject(stage) ? stage["source-table"] : undefined;

  if (typeof tableId !== "number") {
    throw new Error(
      `The instance returned no table for ${reference.join(".")}.`,
    );
  }

  return tableId;
}

/** The query of the app's question with `entityId`, read from its YAML file. */
export async function fetchDevQuery(
  store: SdkStore,
  entityId: string,
): Promise<DatasetQuery> {
  const file = await fetchDevFile(entityId);

  if (!isQuestionFile(file)) {
    throw new Error(`The file of ${entityId} is not a question.`);
  }

  return toInstanceQuery(store, file.dataset_query);
}

/** The app's implicit action with `entityId`, read from its YAML file. */
export async function fetchDevAction(
  store: SdkStore,
  entityId: string,
): Promise<DevAction> {
  const file = await fetchDevFile(entityId);

  if (!isImplicitActionFile(file)) {
    throw new Error(`The file of ${entityId} is not an implicit action.`);
  }

  const { implicit, visualization_settings } = file;
  const [{ kind, table_id }] = implicit;

  return {
    kind,
    table_id: await toInstanceTableId(store, table_id),
    visualization_settings,
  };
}

/**
 * The HTTP action with `entityId` that the app lists, read from its YAML file:
 * the keys of the file but its collection, as the dev preview runs it.
 */
export async function fetchDevHttpAction(
  entityId: string,
): Promise<HttpActionFileAction> {
  const file = await fetchDevFile(entityId);

  if (!isHttpActionFile(file)) {
    throw new Error(`The file of ${entityId} is not an HTTP action.`);
  }

  const {
    collection_id: _collectionId,
    "serdes/meta": _meta,
    ...action
  } = file;

  return action;
}
