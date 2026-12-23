import fetchMock from "fetch-mock";

import type {
  OAuthClient,
  OAuthClientDetail,
  OAuthClientId,
  OAuthClientListResponse,
} from "metabase-types/api";

export const setupListOAuthClientsEndpoint = (
  clients: OAuthClient[] = [],
  overrides: Partial<OAuthClientListResponse> = {},
) => {
  const response: OAuthClientListResponse = {
    data: clients,
    total: clients.length,
    limit: null,
    offset: null,
    ...overrides,
  };
  fetchMock.get("path:/api/ee/oauth-client-management", response);
};

export const setupListOAuthClientsErrorEndpoint = () => {
  fetchMock.get("path:/api/ee/oauth-client-management", { status: 500 });
};

export const setupGetOAuthClientEndpoint = (client: OAuthClientDetail) => {
  fetchMock.get(
    `path:/api/ee/oauth-client-management/${encodeURIComponent(client.client_id)}`,
    client,
  );
};

export const setupGetOAuthClientNotFoundEndpoint = (
  clientId: OAuthClientId,
) => {
  fetchMock.get(
    `path:/api/ee/oauth-client-management/${encodeURIComponent(clientId)}`,
    { status: 404 },
  );
};
