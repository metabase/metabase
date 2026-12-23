import { t } from "ttag";

import type { OAuthClient } from "metabase-types/api";

export const getOAuthClientName = (client: OAuthClient): string =>
  client.client_name || t`Unnamed client`;

export const getRevokerName = (client: OAuthClient): string | undefined =>
  client.revoked_by?.common_name ?? client.revoked_by?.email;
