import { t } from "ttag";

import {
  DetailSidebarHeader,
  DetailSidebarShell,
  DetailSidebarTitle,
} from "metabase/common/components/DetailSidebar";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Text } from "metabase/ui";
import * as Urls from "metabase/urls";

import { getOAuthClientName } from "../utils";

import { ClientActivity } from "./ClientActivity";
import { ClientDetails } from "./ClientDetails";
import { ClientUsers } from "./ClientUsers";
import type { OAuthClientDetailSidebarProps } from "./types";
import { useShownClient } from "./use-shown-client";

export const OAuthClientDetailSidebar = ({
  clientId,
  clientFromPage,
  prevClientId,
  nextClientId,
  onNavigate,
  onClose,
}: OAuthClientDetailSidebarProps) => {
  const { client, detail, isLoading, error, detailError } = useShownClient(
    clientId,
    clientFromPage,
  );

  return (
    <DetailSidebarShell data-testid="oauth-client-detail-sidebar">
      <DetailSidebarHeader
        prevId={prevClientId}
        nextId={nextClientId}
        previousLabel={t`Previous client`}
        nextLabel={t`Next client`}
        detailPath={Urls.monitorOAuthClientDetail(clientId)}
        onNavigate={onNavigate}
        onClose={onClose}
      />
      <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
        {client ? (
          <>
            <DetailSidebarTitle
              typeLabel={t`OAuth client`}
              title={getOAuthClientName(client)}
            />
            <ClientDetails
              client={client}
              detail={detail}
              hasDetailError={detailError !== undefined}
            />
            <ClientUsers users={detail?.users} error={detailError} />
            <ClientActivity clientId={clientId} />
          </>
        ) : (
          <Text c="text-secondary">{t`This client is no longer registered.`}</Text>
        )}
      </LoadingAndErrorWrapper>
    </DetailSidebarShell>
  );
};
