import fetchMock from "fetch-mock";

import type { UserKeyValue, UserKeyValueKey } from "metabase-types/api";

export const setupUserKeyValueEndpoints = ({
  namespace,
  key,
  value,
}: UserKeyValue) => {
  // Fetch Mock doesn't seem to work when you use calls(name) and name has underscores *sigh*
  const name = `user-key-value-${namespace}-${key}`.replace("_", "-");

  const getName = `get-${name}`;
  const putName = `put-${name}`;
  fetchMock.get(
    `path:/api/user-key-value/namespace/${namespace}/key/${key}`,
    new Response(JSON.stringify(value), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    }),
    {
      name: getName,
    },
  );

  fetchMock.put(
    `path:/api/user-key-value/namespace/${namespace}/key/${key}`,
    { status: 200 },
    {
      name: putName,
    },
  );

  fetchMock.delete(
    `path:/api/user-key-value/namespace/${namespace}/key/${key}`,
    { status: 200 },
  );

  return {
    names: {
      get: getName,
      put: putName,
    },
  };
};

export function setupGetUserKeyValueEndpoint(kv: UserKeyValue) {
  fetchMock.get(
    `path:/api/user-key-value/namespace/${kv.namespace}/key/${kv.key}`,
    new Response(JSON.stringify(kv.value), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    }),

    { name: "get-key-value" },
  );
}

export function setupNullGetUserKeyValueEndpoints() {
  // A missing key has no stored value, so the backend returns 204 No Content
  // (the `defendpoint` handler returns nil, which the response middleware maps
  // to a 204). The client normalizes that to `null`.
  return fetchMock.get(
    `express:/api/user-key-value/namespace/:namespace/key/:key`,
    { status: 204 },
  );
}

export function setupUpdateUserKeyValueEndpoint(kv: UserKeyValue) {
  return fetchMock.put(
    `path:/api/user-key-value/namespace/${kv.namespace}/key/${kv.key}`,
    { status: 200, body: kv.value },
  );
}

export function setupDeleteUserKeyValueEndpoint(k: UserKeyValueKey) {
  return fetchMock.delete(
    `path:/api/user-key-value/namespace/${k.namespace}/key/${k.key}`,
    { status: 200 },
  );
}

export function setupUserAcknowledgementEndpoints({
  key,
  value,
}: {
  key: string;
  value: boolean;
}) {
  return setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key,
    value,
  });
}

/**
 * Serves the acknowledgement from a store that the PUT handler changes, so a
 * later GET returns what the app stored.
 */
export function setupUserAcknowledgementStoreEndpoints({
  key,
  value,
}: {
  key: string;
  value: boolean;
}) {
  const url = `path:/api/user-key-value/namespace/user_acknowledgement/key/${key}`;
  let storedValue: unknown = value;
  fetchMock.get(url, () => jsonResponse(storedValue));
  fetchMock.put(url, (call) => {
    storedValue = JSON.parse(String(call.options.body)) ?? storedValue;
    return jsonResponse(storedValue);
  });
}

function jsonResponse(value: unknown) {
  return new Response(JSON.stringify(value), {
    status: 200,
    headers: { "Content-Type": "application/json" },
  });
}

export function setupLastDownloadFormatEndpoints({
  last_download_format = "csv" as const,
  last_table_download_format = "csv" as const,
} = {}) {
  return setupUserKeyValueEndpoints({
    namespace: "last_download_format",
    key: "download_format_preference",
    value: {
      last_download_format,
      last_table_download_format,
    },
  });
}
