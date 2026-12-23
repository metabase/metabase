import fetchMock from "fetch-mock";

import type { OAuthClient, OAuthClientListResponse } from "metabase-types/api";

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
