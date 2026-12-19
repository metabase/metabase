import { Fragment, type ReactNode } from "react";
import { t } from "ttag";

import { getFormattedTime } from "metabase/common/components/DateTime";
import CS from "metabase/css/core/index.css";
import { Box, Text } from "metabase/ui";
import type { OAuthGrant } from "metabase-types/api";

import { getRedirectTargets } from "../utils";

import S from "./ConnectedAppDetails.module.css";

export type ConnectedAppDetail = {
  label: string;
  value: ReactNode;
};

/** Facts about an app as labeled rows, the labels in one column and every row in body text. */
export function ConnectedAppDetails({
  details,
}: {
  details: ConnectedAppDetail[];
}) {
  return (
    <Box component="dl" m={0} className={S.details}>
      {details.map(({ label, value }) => (
        <Fragment key={label}>
          <Text component="dt" c="text-secondary">
            {label}
          </Text>
          <Box component="dd" m={0} className={CS.textWrap}>
            {value}
          </Box>
        </Fragment>
      ))}
    </Box>
  );
}

/** The row naming where the app's access goes, or no row when none of its redirect URIs says where. */
export function getRedirectDetails(
  redirectsTo: OAuthGrant["redirects_to"],
): ConnectedAppDetail[] {
  const targets = getRedirectTargets(redirectsTo);
  return targets == null ? [] : [{ label: t`Granted to`, value: targets }];
}

/** The day an app connected, in the viewer's timezone, as they remember approving it, not the report timezone's. */
export function formatConnectedDate(connectedAt: OAuthGrant["connected_at"]) {
  return getFormattedTime(connectedAt, "day", { local: true });
}
