import { useCallback } from "react";
import { msgid, ngettext, t } from "ttag";

import { useRevocation } from "metabase/common/hooks/use-revocation";
import { useRevokeOAuthClientsMutation } from "metabase-enterprise/api";
import type {
  OAuthClient,
  RevokeOAuthClientsRequest,
} from "metabase-types/api";

import { getOAuthClientName } from "../utils";

type UseClientRevocationOptions = {
  onRevoked: (request: RevokeOAuthClientsRequest) => void;
};

export function useClientRevocation({ onRevoked }: UseClientRevocationOptions) {
  const [revokeOAuthClients, { isLoading: isRevoking }] =
    useRevokeOAuthClientsMutation();

  const { confirmModal, confirmRevoke } =
    useRevocation<RevokeOAuthClientsRequest>({
      revoke: revokeOAuthClients,
      messages: {
        revoked: (count) =>
          ngettext(
            msgid`Revoked ${count} client`,
            `Revoked ${count} clients`,
            count,
          ),
        raced: (count) =>
          ngettext(
            msgid`${count} more client matched while revoking`,
            `${count} more clients matched while revoking`,
            count,
          ),
        failed: () => t`Could not revoke clients.`,
      },
      onRevoked,
    });

  const revokeSelected = useCallback(
    (clients: OAuthClient[]) => {
      const request = { ids: clients.map((client) => client.client_id) };
      const count = clients.length;

      if (count === 1) {
        const [onlyClient] = clients;
        const name = getOAuthClientName(onlyClient);
        confirmRevoke({
          title: t`Revoke this client?`,
          message: t`Everyone who connected ${name} will lose access. To connect again, the program has to register as a new client and be approved. This can't be undone.`,
          request,
        });
        return;
      }

      confirmRevoke({
        title: ngettext(
          msgid`Revoke ${count} client?`,
          `Revoke ${count} clients?`,
          count,
        ),
        message: t`Everyone who connected these clients will lose access. To connect again, each program has to register as a new client and be approved. This can't be undone.`,
        request,
      });
    },
    [confirmRevoke],
  );

  // an empty body, not the page's filters: "revoke all" means every active client
  const revokeAll = useCallback(() => {
    confirmRevoke({
      title: t`Revoke all OAuth clients?`,
      message: t`This revokes every active client, including any that the search and filters hide. Every connected client will lose access. To connect again, each program has to register as a new client and be approved. This can't be undone.`,
      request: {},
    });
  }, [confirmRevoke]);

  const revokeClient = useCallback(
    (client: OAuthClient) => revokeSelected([client]),
    [revokeSelected],
  );

  return { isRevoking, confirmModal, revokeSelected, revokeAll, revokeClient };
}
