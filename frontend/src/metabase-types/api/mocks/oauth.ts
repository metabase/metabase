import type {
  ListOAuthAuthorizationsResponse,
  OAuthAuthorization,
  OAuthGrant,
  RevokeOAuthGrantResponse,
} from "metabase-types/api";

export const createMockOAuthAuthorization = (
  opts?: Partial<OAuthAuthorization>,
): OAuthAuthorization => ({
  id: 1,
  oauth_client_id: 10,
  client_id: "8f1b2c3d-0000-4a5b-8c9d-000000000001",
  user_id: 3,
  event_type: "approved",
  created_at: "2026-05-01T10:00:00Z",
  client_name: "Claude Code",
  client_uri: "https://claude.ai",
  registration_type: "dynamic",
  application_type: "native",
  redirect_uris: ["https://claude.ai/oauth/callback"],
  user_email: "user@example.com",
  user_first_name: "Test",
  user_last_name: "User",
  ...opts,
});

export const createMockListOAuthAuthorizationsResponse = (
  opts?: Partial<ListOAuthAuthorizationsResponse>,
): ListOAuthAuthorizationsResponse => ({
  data: [createMockOAuthAuthorization()],
  total: 1,
  limit: 50,
  offset: 0,
  ...opts,
});

export const createMockOAuthGrant = (
  opts?: Partial<OAuthGrant>,
): OAuthGrant => ({
  client_id: "8f1b2c3d-0000-4a5b-8c9d-000000000002",
  client_name: "Heron CLI",
  redirects_to: { local_app: true, web_hosts: [] },
  scopes: [
    {
      scope: "mb:full",
      description: "Full access as your user account",
      full_access: true,
    },
  ],
  connected_at: "2026-05-01T10:00:00Z",
  ...opts,
});

export const createMockRevokeOAuthGrantResponse = (
  opts?: Partial<RevokeOAuthGrantResponse>,
): RevokeOAuthGrantResponse => ({
  revoked: 1,
  ...opts,
});
