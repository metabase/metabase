import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { SortDirection } from "./sorting";
import type { UserId } from "./user";

export type OAuthClientId = string;

export const OAUTH_CLIENT_STATUSES = ["active", "revoked"] as const;
export type OAuthClientStatus = (typeof OAUTH_CLIENT_STATUSES)[number];

export type OAuthClientStatusFilter = OAuthClientStatus | "all";

export type OAuthClientRevoker = {
  id: UserId;
  email: string;
  common_name: string | null;
};

export type OAuthClient = {
  client_id: OAuthClientId;
  client_name: string | null;
  client_uri: string | null;
  redirect_uris: string[];
  scopes: string[];
  application_type: string | null;
  created_at: string;
  status: OAuthClientStatus;
  revoked_at: string | null;
  revoked_by: OAuthClientRevoker | null;
  last_used_at: string | null;
  live_access_tokens: number;
  user_count: number;
  current: boolean;
};

export type OAuthClientUser = {
  id: UserId;
  email: string;
  common_name: string | null;
  live_access_tokens: number;
  live_refresh_tokens: number;
  last_approved_at: string | null;
};

export type OAuthClientDetail = OAuthClient & {
  contacts: string[];
  users: OAuthClientUser[];
};

export const OAUTH_CLIENT_SORT_COLUMNS = [
  "created_at",
  "client_name",
  "live_access_tokens",
  "user_count",
  "revoked_at",
  "last_used_at",
] as const;
export type OAuthClientSortColumn = (typeof OAUTH_CLIENT_SORT_COLUMNS)[number];

export type OAuthClientFilterParams = {
  ids?: OAuthClientId[];
  "user-id"?: UserId;
  "registered-before"?: string;
  "registered-after"?: string;
};

export type OAuthClientListParams = PaginationRequest &
  OAuthClientFilterParams & {
    status?: OAuthClientStatusFilter;
    query?: string;
    "revoked-before"?: string;
    "revoked-after"?: string;
    "last-used-before"?: string;
    "last-used-after"?: string;
    "sort-column"?: OAuthClientSortColumn;
    "sort-direction"?: SortDirection;
  };

export type OAuthClientListResponse = PaginationResponse & {
  data: OAuthClient[];
};

/**
 * Only dynamically registered clients match. An empty request revokes every
 * active one, except the client that issued the caller's own bearer token.
 */
export type RevokeOAuthClientsRequest = OAuthClientFilterParams & {
  /** Spares the client that issued the caller's bearer token. Defaults to true. */
  "exclude-current"?: boolean;
};

export type RevokeOAuthClientsResponse = {
  revoked: number;
  /**
   * Counts access and refresh tokens, expired ones included, so it can exceed
   * `live_access_tokens`.
   */
  tokens_revoked: number;
  user_ids: UserId[];
  remaining: number;
};
