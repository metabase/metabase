import { t } from "ttag";

import type { OAuthGrant, OAuthRedirectDestinations } from "metabase-types/api";

/** The name a client registered with, or a placeholder when it gave none. */
export function getAppName(clientName: OAuthGrant["client_name"]): string {
  return clientName ?? t`Unnamed app`;
}

/** Where an app sends the user back to after they sign in, or `null` when none of its redirect URIs says where. */
export function getRedirectTargets({
  local_app,
  web_hosts,
}: OAuthRedirectDestinations): string | null {
  const targets = local_app
    ? [t`An app on your device`, ...web_hosts]
    : web_hosts;
  return targets.length > 0 ? targets.join(", ") : null;
}
