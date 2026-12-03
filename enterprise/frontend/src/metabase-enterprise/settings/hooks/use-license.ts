import { useCallback, useEffect, useState } from "react";
import { t } from "ttag";

import { useGetTokenStatusQuery } from "metabase/api";
import { getErrorStatus } from "metabase/api/client/errors";
import { useUpdateSettingMutation } from "metabase/settings";
import { reload } from "metabase/utils/dom";

export const LICENSE_ACCEPTED_URL_HASH = "#activated";

const getInvalidTokenError = () =>
  t`This token doesn't seem to be valid. Double-check it, then contact support if you think it should be working.`;

const getUnableToValidateToken = () =>
  // eslint-disable-next-line metabase/no-literal-metabase-strings
  t`We're having trouble validating your token. Please double-check that your instance can connect to Metabase's servers.`;

export const useLicense = (onActivated?: () => void) => {
  const {
    data: tokenStatus,
    error: statusError,
    isLoading: loading,
  } = useGetTokenStatusQuery(undefined, { refetchOnMountOrArgChange: true });
  const [isUpdating, setIsUpdating] = useState(false);
  const [activationError, setActivationError] = useState<string>();
  const [updateSetting] = useUpdateSettingMutation();

  useEffect(() => {
    if (window.location.hash === LICENSE_ACCEPTED_URL_HASH) {
      history.pushState("", document.title, window.location.pathname);
      onActivated?.();
    }
  }, [onActivated]);

  const updateToken = useCallback(
    async (token: string) => {
      try {
        setActivationError(undefined);
        setIsUpdating(true);
        await updateSetting({
          key: "premium-embedding-token",
          value: token,
        }).unwrap();

        // In order to apply pro and enterprise features we need to perform a full reload
        const isValidTokenAccepted = token.trim().length > 0;
        if (isValidTokenAccepted) {
          window.location.href += LICENSE_ACCEPTED_URL_HASH;
        }
        reload();
      } catch (error) {
        if (getErrorStatus(error) === 503) {
          setActivationError(getUnableToValidateToken());
        } else {
          setActivationError(getInvalidTokenError());
        }
      } finally {
        setIsUpdating(false);
      }
    },
    [updateSetting],
  );

  const unableToCheckStatus =
    statusError && getErrorStatus(statusError) !== 404;

  return {
    isUpdating,
    activationError,
    error:
      activationError ??
      (unableToCheckStatus && !isUpdating
        ? getUnableToValidateToken()
        : undefined),
    tokenStatus: statusError ? undefined : tokenStatus,
    loading,
    updateToken,
  };
};
