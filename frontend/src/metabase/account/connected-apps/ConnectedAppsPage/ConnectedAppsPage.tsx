import { t } from "ttag";

import noResultsSource from "assets/img/no_results.svg";
import { useListOAuthGrantsQuery } from "metabase/account/api/oauth-grants";
import { getErrorStatus } from "metabase/api/client/errors";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Box, Image, Stack } from "metabase/ui";

import { ConnectedAppCard } from "./ConnectedAppCard";
import { useGrantRevocation } from "./use-grant-revocation";

/** The apps the current user signed in to Metabase from, each with a way to revoke its access. */
export function ConnectedAppsPage() {
  const {
    data: grants,
    isLoading,
    error,
  } = useListOAuthGrantsQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  const {
    confirmModal,
    confirmRevoke,
    revokingClientId,
    getRevokeButtonRef,
    emptyStateRef,
  } = useGrantRevocation({ grants });
  const applicationName = useSelector(getApplicationName);

  const emptyStateTitle = t`No connected apps`;

  // The grants API refuses a full-app embedding session.
  if (getErrorStatus(error) === 403) {
    return (
      <EmptyState
        title={t`Connected apps aren't available here`}
        message={t`Open ${applicationName} on its own, not inside another app, to see and revoke the apps connected to your account.`}
        illustrationElement={<Image src={noResultsSource} alt="" />}
      />
    );
  }

  if (isLoading || error || !grants) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return (
    <>
      {grants.length === 0 ? (
        <Box
          ref={emptyStateRef}
          tabIndex={-1}
          role="group"
          aria-label={emptyStateTitle}
        >
          <EmptyState
            title={emptyStateTitle}
            message={t`When you sign in to ${applicationName} from a command line tool or an AI assistant, the app shows up here.`}
            illustrationElement={<Image src={noResultsSource} alt="" />}
          />
        </Box>
      ) : (
        <Stack gap="lg" my="lg">
          {grants.map((grant) => (
            <ConnectedAppCard
              key={grant.client_id}
              grant={grant}
              revokingClientId={revokingClientId}
              onRevoke={confirmRevoke}
              revokeButtonRef={getRevokeButtonRef(grant.client_id)}
            />
          ))}
        </Stack>
      )}
      {confirmModal}
    </>
  );
}
