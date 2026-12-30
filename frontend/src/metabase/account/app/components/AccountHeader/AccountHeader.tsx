import { useMemo } from "react";
import { t } from "ttag";

import { useListOAuthGrantsQuery } from "metabase/account/api/oauth-grants";
import { hasAuthenticationSettings } from "metabase/account/utils";
import { UserAvatar } from "metabase/common/components/UserAvatar";
import { useSetting } from "metabase/settings";
import { Box, Flex, Tabs, Title, rem } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";
import { getFullName } from "metabase/utils/user";
import type { User } from "metabase-types/api";

import S from "./AccountHeader.module.css";

type AccountHeaderProps = {
  user: User;
  path?: string;
  onChangeLocation?: (nextLocation: string) => void;
};

/**
 * Whether to show the Connected apps tab: outside an embedding iframe, whose session the grants API refuses, while
 * apps can connect or some still are. With MCP off an app can still hold a token for the whole API, and the user must
 * be able to revoke it. Shown on its own page whatever the rest says, so the page always has its tab.
 */
function useHasConnectedAppsTab(path: string | undefined) {
  const isMcpEnabled = useSetting("mcp-enabled?");
  const isEmbedded = isWithinIframe();
  const { data: grants = [] } = useListOAuthGrantsQuery(undefined, {
    skip: isEmbedded || isMcpEnabled,
  });
  const isConnectedAppsPage = path === Urls.accountConnectedApps();
  const canManageConnectedApps =
    !isEmbedded && (isMcpEnabled || grants.length > 0);
  return isConnectedAppsPage || canManageConnectedApps;
}

export const AccountHeader = ({
  user,
  path,
  onChangeLocation,
}: AccountHeaderProps) => {
  const mfaEnforcement = useSetting("mfa-enforcement");
  const hasAuthenticationTab = hasAuthenticationSettings(user, mfaEnforcement);
  const hasConnectedAppsTab = useHasConnectedAppsTab(path);

  const tabs = useMemo(
    () => [
      { name: t`Profile`, value: Urls.accountSettings() },
      ...(hasAuthenticationTab
        ? [{ name: t`Authentication`, value: Urls.accountAuthentication() }]
        : []),
      { name: t`Login History`, value: Urls.accountLoginHistory() },
      ...(hasConnectedAppsTab
        ? [{ name: t`Connected apps`, value: Urls.accountConnectedApps() }]
        : []),
      { name: t`Notifications`, value: Urls.accountNotifications() },
    ],
    [hasAuthenticationTab, hasConnectedAppsTab],
  );

  const userFullName = getFullName(user);

  return (
    <Flex
      data-testid="account-header"
      direction="column"
      justify="center"
      align="center"
      bg="background_page-primary"
      pt={{ base: "sm", sm: "lg" }}
    >
      <Flex direction="column" align="center" p={{ base: "lg", md: rem(64) }}>
        <Box mb={{ base: "sm", sm: "lg" }}>
          <UserAvatar user={user} className={S.avatar} />
        </Box>
        {userFullName && (
          <Title order={2} fz="md" ta="center" mb="xxs">
            {userFullName}
          </Title>
        )}
        <Title order={3} fz="md" fw="normal" ta="center" c="text-secondary">
          {user.email}
        </Title>
      </Flex>
      <Tabs
        listBorder={false}
        value={path ?? null}
        onChange={(value) => value && onChangeLocation?.(value)}
      >
        <Tabs.List>
          {tabs.map((tab) => (
            <Tabs.Tab key={tab.value} value={tab.value}>
              {tab.name}
            </Tabs.Tab>
          ))}
        </Tabs.List>
      </Tabs>
    </Flex>
  );
};
