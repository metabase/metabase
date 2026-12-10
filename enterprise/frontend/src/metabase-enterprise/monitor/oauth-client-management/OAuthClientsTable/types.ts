import type { OAuthClient, OAuthClientId } from "metabase-types/api";

export type OAuthClientRow = OAuthClient & { id: OAuthClientId };
