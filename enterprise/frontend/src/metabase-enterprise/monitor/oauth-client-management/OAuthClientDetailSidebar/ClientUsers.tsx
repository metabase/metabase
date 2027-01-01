import { c, msgid, ngettext, t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Box, Stack, Text } from "metabase/ui";
import type { OAuthClientUser } from "metabase-types/api";

import { getOAuthClientUserName } from "../utils";

import type { ClientUsersProps } from "./types";

const getLiveAccessTokensLabel = (count: number) =>
  count === 0
    ? t`No live access token`
    : ngettext(
        msgid`${count} live access token`,
        `${count} live access tokens`,
        count,
      );

const getLiveRefreshTokensLabel = (count: number) =>
  count === 0
    ? t`No live refresh token`
    : ngettext(
        msgid`${count} live refresh token`,
        `${count} live refresh tokens`,
        count,
      );

const UserValue = ({ user }: { user: OAuthClientUser }) => (
  <Stack gap={0}>
    <Text size="md" c="text-primary">
      {getLiveAccessTokensLabel(user.live_access_tokens)}
    </Text>
    <Text size="md" c="text-primary">
      {getLiveRefreshTokensLabel(user.live_refresh_tokens)}
    </Text>
    <Text size="sm" c="text-secondary">
      {user.last_approved_at
        ? c("{0} is a date and time").jt`Last approved ${(
            <DateTime
              key="last-approved"
              value={user.last_approved_at}
              unit="minute"
            />
          )}`
        : t`No approval on record`}
    </Text>
  </Stack>
);

export const ClientUsers = ({ users, error }: ClientUsersProps) => (
  <Box data-testid="oauth-client-users">
    <SidebarSection title={t`Users`}>
      <LoadingAndErrorWrapper
        loading={users === undefined}
        error={error}
        noWrapper
      >
        {users?.length === 0 ? (
          <Text c="text-secondary">{t`No one holds a live access or refresh token for this client right now.`}</Text>
        ) : (
          <DetailsTable>
            {users?.map((user) => (
              <DetailsRow
                key={user.id}
                label={getOAuthClientUserName(user)}
                value={<UserValue user={user} />}
              />
            ))}
          </DetailsTable>
        )}
      </LoadingAndErrorWrapper>
    </SidebarSection>
  </Box>
);
