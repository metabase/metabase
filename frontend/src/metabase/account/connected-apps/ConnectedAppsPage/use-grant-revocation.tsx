import { useCallback } from "react";
import { t } from "ttag";

import { useRevokeOAuthGrantMutation } from "metabase/account/api/oauth-grants";
import { useRevocation } from "metabase/common/hooks/use-revocation";
import { Stack, Text } from "metabase/ui";
import type { OAuthGrant } from "metabase-types/api";

import {
  ConnectedAppDetails,
  formatConnectedDate,
  getRedirectDetails,
} from "./ConnectedAppDetails";
import { useRevokeFocus } from "./use-revoke-focus";
import { getAppName } from "./utils";

type UseGrantRevocationOptions = {
  grants: OAuthGrant[] | undefined;
};

/**
 * A confirm dialog that revokes an app's access, then reports the outcome in one toast and keeps keyboard focus in the
 * list. `revokingClientId` is the client id of the app being revoked while a revoke is in flight. The list refreshes
 * itself, so the revoked app's card goes away. Give each card's button `getRevokeButtonRef(clientId)` and the empty
 * state `emptyStateRef`.
 */
export function useGrantRevocation({ grants }: UseGrantRevocationOptions) {
  const [revokeGrant, { isLoading, originalArgs }] =
    useRevokeOAuthGrantMutation();
  const revokingClientId = isLoading ? originalArgs : undefined;
  const { keepFocusOn, moveFocusPast, getRevokeButtonRef, emptyStateRef } =
    useRevokeFocus({ grants, revokingClientId });

  const { confirmModal, confirmRevoke } = useRevocation<OAuthGrant>({
    revoke: ({ client_id }) => {
      keepFocusOn(client_id);
      return revokeGrant(client_id);
    },
    messages: {
      revoked: (_count, { client_name }) =>
        t`Revoked access for ${getAppName(client_name)}`,
      failed: ({ client_name }) =>
        t`Could not revoke access for ${getAppName(client_name)}.`,
    },
    onRevoked: ({ client_id }) => moveFocusPast(client_id),
  });

  const confirmGrantRevoke = useCallback(
    (grant: OAuthGrant) => {
      const name = getAppName(grant.client_name);
      confirmRevoke({
        title: t`Revoke access for ${name}?`,
        message: (
          <Stack gap="lg">
            <Text>
              {t`${name} will lose access to your account. It will need your approval to connect again.`}
            </Text>
            <ConnectedAppDetails
              details={[
                ...getRedirectDetails(grant.redirects_to),
                {
                  label: t`Connected`,
                  value: formatConnectedDate(grant.connected_at),
                },
              ]}
            />
          </Stack>
        ),
        request: grant,
      });
    },
    [confirmRevoke],
  );

  return {
    confirmModal,
    confirmRevoke: confirmGrantRevoke,
    revokingClientId,
    getRevokeButtonRef,
    emptyStateRef,
  };
}
