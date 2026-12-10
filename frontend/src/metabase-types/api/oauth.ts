import type { PaginationRequest, PaginationResponse } from "./pagination";

export const OAUTH_CLIENT_EVENT_TYPES = [
  "registered",
  "approved",
  "denied",
  "grant_revoked",
  "revoked",
] as const;
export type OAuthClientEventType = (typeof OAUTH_CLIENT_EVENT_TYPES)[number];

/** One row of the OAuth client audit log. Client columns are `null` once the client is deleted. */
export interface OAuthAuthorization {
  id: number;
  oauth_client_id: number | null;
  client_id: string | null;
  /** The deciding user, the user who revoked their own grant, or the admin for a `revoked` event; null for `registered` events. */
  user_id: number | null;
  event_type: OAuthClientEventType;
  created_at: string;
  client_name: string | null;
  client_uri: string | null;
  registration_type: string | null;
  application_type: string | null;
  redirect_uris: string[] | null;
  user_email: string | null;
  user_first_name: string | null;
  user_last_name: string | null;
}

export type ListOAuthAuthorizationsRequest = {
  "client-id"?: string | null;
  "event-type"?: OAuthClientEventType | null;
} & PaginationRequest;

export type ListOAuthAuthorizationsResponse = {
  data: OAuthAuthorization[];
} & PaginationResponse;

export type OAuthGrantScope = {
  scope: string;
  /** What the scope allows, in the words the consent page used. */
  description: string;
  /** Whether the scope grants everything the user can do. */
  full_access: boolean;
};

/** Where a client's registered redirect URIs send the user after they sign in. */
export type OAuthRedirectDestinations = {
  /** Whether any goes to an app on the user's own device, through a loopback host or a private-use scheme. */
  local_app: boolean;
  /** Where the others go: the host of a web URI, else its scheme with its host, such as `x-safari-https://example.com`. */
  web_hosts: string[];
};

/**
 * A client the current user granted access to: the live tokens they hold for it, grouped.
 * `client_name` is chosen by the client at registration, so it is untrusted text.
 */
export type OAuthGrant = {
  client_id: string;
  client_name: string | null;
  redirects_to: OAuthRedirectDestinations;
  scopes: OAuthGrantScope[];
  connected_at: string;
};

export type RevokeOAuthGrantResponse = {
  /** 1 when this call revoked the grant, 0 when there was none to revoke. */
  revoked: number;
};
