import type { OAuthClient, OAuthClientRevoker } from "metabase-types/api";

export const createMockOAuthClientRevoker = (
  opts: Partial<OAuthClientRevoker> = {},
): OAuthClientRevoker => ({
  id: 1,
  email: "admin@metabase.test",
  common_name: "Test Admin",
  ...opts,
});

export const createMockOAuthClient = (
  opts: Partial<OAuthClient> = {},
): OAuthClient => ({
  client_id: "8f1b2c3d-0000-4a5b-8c9d-000000000001",
  client_name: "Claude Code",
  client_uri: "https://claude.ai",
  redirect_uris: ["https://claude.ai/oauth/callback"],
  scopes: ["mb:full"],
  application_type: "native",
  created_at: "2026-09-01T12:00:00Z",
  status: "active",
  revoked_at: null,
  revoked_by: null,
  last_used_at: "2026-09-28T08:30:00Z",
  live_access_tokens: 2,
  user_count: 1,
  current: false,
  ...opts,
});
