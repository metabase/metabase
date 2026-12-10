import { skipToken } from "metabase/api";
import { isResourceNotFoundError } from "metabase/utils/errors";
import { useGetOAuthClientQuery } from "metabase-enterprise/api";
import type { OAuthClient, OAuthClientId } from "metabase-types/api";

export function useShownClient(
  clientId: OAuthClientId | undefined,
  clientFromPage: OAuthClient | undefined,
) {
  const { currentData: detail, error } = useGetOAuthClientQuery(
    clientId ?? skipToken,
  );
  const isUnknownClient = isResourceNotFoundError(error);
  const client = isUnknownClient ? undefined : (detail ?? clientFromPage);
  const requestError = isUnknownClient ? undefined : error;

  return {
    client,
    detail: isUnknownClient ? undefined : detail,
    isLoading: client === undefined && !isUnknownClient && error === undefined,
    error: client === undefined ? requestError : undefined,
    // the list row is still shown, so only what the row lacks is missing
    detailError: client === undefined ? undefined : requestError,
  };
}
