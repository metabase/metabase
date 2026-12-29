import fetchMock from "fetch-mock";
import _ from "underscore";

import { shouldSchemaBePassedAsQueryParam } from "metabase/api";
import { isTypePK } from "metabase-lib/v1/types/utils/isa";
import type {
  AutocompleteSuggestion,
  Database,
  DatabaseAnonymousReach,
  DatabaseId,
  DatabaseUsageInfo,
  Engine,
  GetDatabaseHealthResponse,
  GetDatabaseSettingsAvailableResponse,
  SchemaName,
} from "metabase-types/api";

import { PERMISSION_ERROR } from "./constants";
import { setupTableEndpoints } from "./table";
import { parseObjectRequestBody } from "./util";

export function setupGetDatabaseEndpoint(
  db: Database,
  {
    delay,
    responseGate,
  }: {
    delay?: number;
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  fetchMock.get(
    `path:/api/database/${db.id}`,
    responseGate ? () => responseGate.then(() => db) : db,
    { delay },
  );
}

export function setupDatabaseEndpoints(db: Database) {
  fetchMock.get(`path:/api/database/${db.id}`, db);
  fetchMock.post(
    `path:/api/database/${db.id}/sync_schema`,
    {},
    { name: `database-${db.id}-sync-schema` },
  );
  fetchMock.post(
    `path:/api/database/${db.id}/rescan_values`,
    {},
    { name: `database-${db.id}-rescan-values` },
  );
  fetchMock.post(`path:/api/database/${db.id}/discard_values`, {});
  fetchMock.get(
    `path:/api/database/${db.id}/healthcheck`,
    {
      body: { status: "ok" },
    },
    { name: `database-${db.id}-healthcheck` },
  );
  setupSchemaEndpoints(db);
  setupDatabaseIdFieldsEndpoints({ database: db });
  db.tables?.forEach((table) => setupTableEndpoints({ ...table, db }));
  setupUpdateDatabaseEndpoint(db);
}

export function setupDatabaseAutocompleteSuggestionsEndpoint({
  databaseId,
  suggestions,
}: {
  databaseId: DatabaseId;
  suggestions: AutocompleteSuggestion[];
}) {
  fetchMock.get(
    `path:/api/database/${databaseId}/autocomplete_suggestions`,
    suggestions,
  );
}

export function setupDatabaseMetadataEndpoint(db: Database) {
  fetchMock.get(`path:/api/database/${db.id}/metadata`, db, {
    name: `database-${db.id}-metadata`,
  });
}

export function setupDatabaseMetadataErrorEndpoint(databaseId: DatabaseId) {
  fetchMock.get(`path:/api/database/${databaseId}/metadata`, 500, {
    name: `database-${databaseId}-metadata`,
  });
}

export function setupUpdateDatabaseEndpoint(db: Database) {
  fetchMock.put(`path:/api/database/${db.id}`, async (call) => {
    const body = await call?.request?.json();
    return { ...db, ...body };
  });
}

/** A request error with the message that the backend sends. */
type DatabaseRequestError = { status: number; message: string };

const isRequestError = (
  value: Database | DatabaseRequestError,
): value is DatabaseRequestError => "message" in value;

/**
 * Serves the database from a store that only the PUT handler changes: PUT
 * stores the database that `updateDatabase` builds from the stored database
 * and the request body, or answers with the error that it returns.
 */
export function setupDatabaseStoreEndpoints(
  database: Database,
  {
    updateDatabase,
  }: {
    updateDatabase: (
      storedDatabase: Database,
      body: Record<string, unknown>,
    ) =>
      | Database
      | DatabaseRequestError
      | Promise<Database | DatabaseRequestError>;
  },
) {
  let storedDatabase = database;
  fetchMock.get(`path:/api/database/${database.id}`, () => storedDatabase);
  fetchMock.put(`path:/api/database/${database.id}`, async (call) => {
    const result = await updateDatabase(
      storedDatabase,
      parseObjectRequestBody(call),
    );
    if (isRequestError(result)) {
      return { status: result.status, body: { message: result.message } };
    }
    storedDatabase = result;
    return storedDatabase;
  });

  return {
    /** The database as the store keeps it now. */
    getDatabase: () => storedDatabase,
  };
}

/**
 * Serves the database from a store that only the router PUT handler changes:
 * PUT stores the user attribute and the anonymous access grant of the request,
 * or answers with `error`.
 */
export function setupRouterDatabaseStoreEndpoints(
  database: Database,
  {
    error,
    responseGate,
  }: {
    error?: DatabaseRequestError;
    /** The answer to PUT waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  let storedDatabase = database;
  fetchMock.get(`path:/api/database/${database.id}`, () => storedDatabase);
  fetchMock.put(
    `path:/api/ee/database-routing/router-database/${database.id}`,
    async (call) => {
      await responseGate;
      if (error) {
        return { status: error.status, body: { message: error.message } };
      }
      const body = parseObjectRequestBody(call);
      storedDatabase = {
        ...storedDatabase,
        router_user_attribute:
          typeof body.user_attribute === "string" ? body.user_attribute : null,
        ...(typeof body.anonymous_access_granted === "boolean" && {
          router_anonymous_access_granted: body.anonymous_access_granted,
        }),
      };
      return 200;
    },
  );
}

/**
 * Answers `GET /api/database/:id/healthcheck` with the health or the error
 * that `getResponse` returns for the `connection-type` of the request.
 */
export function setupDatabaseHealthEndpoint(
  databaseId: DatabaseId,
  getResponse: (
    connectionType: string | null,
  ) => GetDatabaseHealthResponse | DatabaseRequestError,
) {
  fetchMock.get(`path:/api/database/${databaseId}/healthcheck`, ({ url }) => {
    const response = getResponse(
      new URL(url).searchParams.get("connection-type"),
    );
    // A top-level `status` is the HTTP status for fetch-mock, so the health
    // goes in `body`
    return typeof response.status === "number"
      ? { status: response.status, body: { message: response.message } }
      : { body: response };
  });
}

export function setupDatabaseSettingsAvailableEndpoint(
  databaseId: DatabaseId,
  response:
    | GetDatabaseSettingsAvailableResponse
    | Promise<GetDatabaseSettingsAvailableResponse> = { settings: {} },
) {
  fetchMock.get(
    `path:/api/database/${databaseId}/settings-available`,
    response,
  );
}

export function setupDatabaseSettingsAvailableEndpointError(
  databaseId: DatabaseId,
  { status, message }: DatabaseRequestError,
) {
  fetchMock.get(`path:/api/database/${databaseId}/settings-available`, {
    status,
    body: { message },
  });
}

export function setupUpdateDatabaseEndpointError(databaseId: Database["id"]) {
  fetchMock.put(`path:/api/database/${databaseId}`, { status: 500 });
}

export function setupPersistDatabaseEndpointError(
  databaseId: DatabaseId,
  { status, message }: DatabaseRequestError,
) {
  fetchMock.post(`path:/api/persist/database/${databaseId}/persist`, {
    status,
    body: { message },
  });
}

export function setupDeleteDatabaseEndpointError({
  databaseId,
  status,
  body,
  delay = 0,
}: {
  databaseId: DatabaseId;
  status: number;
  body: Record<string, unknown>;
  delay?: number;
}) {
  fetchMock.delete(
    `path:/api/database/${databaseId}`,
    { status, body },
    { delay },
  );
}

export function setupDatabaseNotFoundEndpoint(databaseId: DatabaseId) {
  const notFound = { status: 404, body: "Not found." };
  fetchMock.get(`path:/api/database/${databaseId}`, notFound);
  fetchMock.get(`path:/api/database/${databaseId}/schemas`, notFound);
}

export function setupCreateDatabaseEndpointError({
  status,
  body,
}: {
  status: number;
  body: string | Record<string, unknown>;
}) {
  fetchMock.post(
    "path:/api/database",
    { status, body },
    { name: "create-database" },
  );
}

export function setupDatabaseHealthcheckEndpoint(databaseId: Database["id"]) {
  fetchMock.get(`path:/api/database/${databaseId}/healthcheck`, {
    body: { status: "ok" },
  });
}

export function setupDatabaseUsageInfoEndpoint(
  db: Database,
  usageInfo: DatabaseUsageInfo,
) {
  fetchMock.get(`path:/api/database/${db.id}/usage_info`, usageInfo);
}

export function setupDatabaseAnonymousReachEndpoint(
  db: Database,
  anonymousReach: DatabaseAnonymousReach | Promise<DatabaseAnonymousReach>,
) {
  fetchMock.get(`path:/api/database/${db.id}/anonymous-reach`, anonymousReach);
}

export function setupDatabaseAnonymousReachEndpointError(
  db: Database,
  { status, message }: DatabaseRequestError,
) {
  fetchMock.get(`path:/api/database/${db.id}/anonymous-reach`, {
    status,
    body: { message },
  });
}

export function setupEnginesEndpoint(
  engines: Record<string, Engine>,
  {
    responseGate,
  }: {
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  fetchMock.get(
    "path:/api/setting/engines",
    responseGate ? () => responseGate.then(() => engines) : engines,
  );
}

export function setupEnginesEndpointError(status: number) {
  fetchMock.get("path:/api/setting/engines", status);
}

export function setupDatabaseListEndpoint(
  databases: Database[],
  {
    responseGate,
  }: {
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  const response = { data: databases, total: databases.length };
  fetchMock.get(
    "path:/api/database",
    responseGate ? () => responseGate.then(() => response) : response,
    { name: "database-list" },
  );
}

export function setupDatabaseListEndpointError({
  status,
  body,
}: {
  status: number;
  body: Record<string, unknown>;
}) {
  fetchMock.get(
    "path:/api/database",
    { status, body },
    { name: "database-list" },
  );
}

export function setupDatabasesEndpoints(databases: Database[], query?: object) {
  if (query) {
    fetchMock.get({
      url: "path:/api/database",
      query,
      response: { data: databases, total: databases.length },
      name: "database-list-with-query",
    });
  }
  setupDatabaseListEndpoint(databases);
  fetchMock.post(
    "path:/api/database",
    async (call) => {
      return await call?.request?.json();
    },
    { name: "database-post" },
  );

  databases.forEach((db) => setupDatabaseEndpoints(db));
}

export const setupSchemaEndpoints = (db: Database) => {
  const schemas = _.groupBy(db.tables ?? [], (table) => table.schema);
  const schemaNames = Object.keys(schemas);
  fetchMock.get(`path:/api/database/${db.id}/schemas`, schemaNames);
  fetchMock.get(`path:/api/database/${db.id}/syncable_schemas`, schemaNames);

  schemaNames.forEach((schema) => {
    const isQueryParam = shouldSchemaBePassedAsQueryParam(schema);
    fetchMock.get({
      url: isQueryParam
        ? `path:/api/database/${db.id}/schema/`
        : `path:/api/database/${db.id}/schema/${encodeURIComponent(schema)}`,
      ...(isQueryParam && { query: { schema } }),
      response: schemas[schema],
      name: `database-${db.id}-schema-${schema}`,
    });
  });
};

export const setupSchemaTablesNotFoundEndpoint = (
  databaseId: DatabaseId,
  schema: SchemaName,
) => {
  const isQueryParam = shouldSchemaBePassedAsQueryParam(schema);
  fetchMock.get({
    url: isQueryParam
      ? `path:/api/database/${databaseId}/schema/`
      : `path:/api/database/${databaseId}/schema/${encodeURIComponent(schema)}`,
    ...(isQueryParam && { query: { schema } }),
    response: { status: 404, body: "Not found." },
    name: `database-${databaseId}-schema-${schema}`,
  });
};

export const setupListDatabaseSchemasEndpoint = (
  databaseId: DatabaseId,
  schemaNames: SchemaName[],
  {
    responseGate,
  }: {
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) => {
  fetchMock.get(`path:/api/database/${databaseId}/schemas`, async () => {
    await responseGate;
    return schemaNames;
  });
};

export function setupDatabaseIdFieldsEndpoints({
  database: { id, tables = [] },
  delay,
}: {
  database: Database;
  /** Holds the response for this many milliseconds */
  delay?: number;
}) {
  const fields = tables.flatMap((table) =>
    (table.fields ?? [])
      .filter((field) => isTypePK(field.semantic_type))
      .map((field) => ({ ...field, table })),
  );

  const name = `database-${id}-idfields`;
  fetchMock.removeRoute(name);

  fetchMock.get(`path:/api/database/${id}/idfields`, fields, {
    name,
    delay,
  });
}

export const setupUnauthorizedSchemaEndpoints = (db: Database) => {
  fetchMock.get(`path:/api/database/${db.id}/schemas`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
};

export function setupUnauthorizedDatabaseEndpoints(db: Database) {
  fetchMock.get(`path:/api/database/${db.id}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });

  setupUnauthorizedSchemaEndpoints(db);
}

export function setupUnauthorizedDatabasesEndpoints(dbs: Database[]) {
  dbs.forEach((db) => setupUnauthorizedDatabaseEndpoints(db));
}

export function setupDatabaseDismissSpinnerEndpoint(db: Database) {
  fetchMock.post(`path:/api/database/${db.id}/dismiss_spinner`, {
    status: 204,
  });
}

export function setupListSyncableDatabaseSchemasEndpoint(
  databaseId: DatabaseId,
  schemaNames: SchemaName[],
) {
  fetchMock.get(
    `path:/api/database/${databaseId}/syncable_schemas`,
    schemaNames,
  );
}
