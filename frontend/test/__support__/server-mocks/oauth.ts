import fetchMock, { type UserRouteConfig } from "fetch-mock";

import type {
  ListOAuthAuthorizationsResponse,
  OAuthGrant,
  RevokeOAuthGrantResponse,
} from "metabase-types/api";

export function setupOAuthAuthorizationsEndpoint(
  response: ListOAuthAuthorizationsResponse,
  options?: UserRouteConfig,
) {
  fetchMock.get("path:/api/oauth/authorizations", response, options);
}

export const LIST_OAUTH_GRANTS_ROUTE = "list-oauth-grants";

/** Registered under `LIST_OAUTH_GRANTS_ROUTE`, so a test can change the list with `fetchMock.modifyRoute`. */
export function setupListOAuthGrantsEndpoint(grants: OAuthGrant[]) {
  fetchMock.get("path:/api/oauth/grants", grants, {
    name: LIST_OAUTH_GRANTS_ROUTE,
  });
}

/** The response the server gives a session it doesn't let manage connected apps, such as a full-app embedding one. */
export function setupListOAuthGrantsForbiddenEndpoint() {
  fetchMock.get("path:/api/oauth/grants", {
    status: 403,
    body: {
      message: "Connected apps can only be managed from a login session.",
    },
  });
}

/** Pass a promise to hold the response until the test resolves it. */
export function setupRevokeOAuthGrantEndpoint(
  clientId: string,
  response: RevokeOAuthGrantResponse | Promise<RevokeOAuthGrantResponse>,
) {
  fetchMock.delete(`path:/api/oauth/grants/${clientId}`, response);
}

export function setupRevokeOAuthGrantErrorEndpoint(
  clientId: string,
  message: string,
) {
  fetchMock.delete(`path:/api/oauth/grants/${clientId}`, {
    status: 500,
    body: { message },
  });
}

/** The request fails the way `fetch` does when the server can't be reached. */
export function setupRevokeOAuthGrantNetworkErrorEndpoint(clientId: string) {
  fetchMock.delete(`path:/api/oauth/grants/${clientId}`, {
    throws: new TypeError("Failed to fetch"),
  });
}
