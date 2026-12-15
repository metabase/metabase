import { c } from "ttag";

import { getFormattedTime } from "metabase/common/components/DateTime";
import CS from "metabase/css/core/index.css";
import { Stack, Text } from "metabase/ui";
import type { OAuthGrant } from "metabase-types/api";

import { getRedirectDescription } from "../utils";

type ConnectedAppDetailsProps = {
  redirectsTo: OAuthGrant["redirects_to"];
  connectedAt: OAuthGrant["connected_at"];
};

/**
 * Where an app redirects and the day it connected, which tell apart two apps with the same name. The day is the
 * viewer's, as they remember approving it, not the report timezone's.
 */
export function ConnectedAppDetails({
  redirectsTo,
  connectedAt,
}: ConnectedAppDetailsProps) {
  const redirectDescription = getRedirectDescription(redirectsTo);
  const connectedOn = getFormattedTime(connectedAt, "day", { local: true });
  return (
    <Stack gap="xs">
      {redirectDescription && (
        <Text c="text-secondary" className={CS.textWrap}>
          {redirectDescription}
        </Text>
      )}
      <Text c="text-secondary" size="sm">
        {c("{0} is the date the app was connected").t`Connected ${connectedOn}`}
      </Text>
    </Stack>
  );
}
