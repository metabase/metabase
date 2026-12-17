import { t } from "ttag";

import { useToast } from "metabase/common/hooks";

import { trackHealthChecksRefreshClicked } from "../../analytics";
import {
  securityCenterApi,
  useListHealthChecksQuery,
  useRecheckHealthChecksMutation,
} from "../../api";

export const REFRESH_POLLING_INTERVAL_MS = 2000;

export const useHealthChecks = () => {
  // the refresh runs in the background, so poll while the last response says it is running
  const { data: cachedData } =
    securityCenterApi.endpoints.listHealthChecks.useQueryState();
  const { data, isLoading, error } = useListHealthChecksQuery(undefined, {
    refetchOnMountOrArgChange: true,
    pollingInterval: cachedData?.refreshing ? REFRESH_POLLING_INTERVAL_MS : 0,
  });
  const [recheckAllMutation, { isLoading: isRecheckStarting }] =
    useRecheckHealthChecksMutation();
  const [sendToast] = useToast();

  const recheckAll = async () => {
    trackHealthChecksRefreshClicked();
    const { error: recheckError } = await recheckAllMutation();
    if (recheckError) {
      sendToast({
        variant: "negative",
        message: t`Failed to refresh health checks. Please try again.`,
      });
    }
  };

  return {
    checks: data?.checks ?? [],
    isLoading,
    error,
    recheckAll,
    isRecheckingAll: isRecheckStarting || (data?.refreshing ?? false),
  };
};
