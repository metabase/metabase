import { t } from "ttag";

import type { OAuthGrant, OAuthRedirectDestinations } from "metabase-types/api";

/** The name a client registered with, or a placeholder when it gave none. */
export function getAppName(clientName: OAuthGrant["client_name"]): string {
  return clientName ?? t`Unnamed app`;
}

/** Where an app sends the user back to after they sign in, or `null` when none of its redirect URIs says where. */
export function getRedirectDescription({
  local_app,
  web_hosts,
}: OAuthRedirectDestinations): string | null {
  const hosts = web_hosts.join(", ");
  const hasWebHosts = web_hosts.length > 0;
  if (local_app && hasWebHosts) {
    return t`Redirects to an app on your device and to ${hosts}`;
  }
  if (local_app) {
    return t`Redirects to an app on your device`;
  }
  if (hasWebHosts) {
    return t`Redirects to ${hosts}`;
  }
  return null;
}
