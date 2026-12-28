import { ForwardRefLink } from "metabase/common/components/Link";
import { trackDataStudioOpened } from "metabase/common/data-studio/analytics";
import { trackMonitorOpened } from "metabase/common/monitor/analytics";
import { Box, Divider, Icon, Menu, Tooltip } from "metabase/ui";

import { useAppSwitcherApps, useCurrentApp } from "../hooks";
import type { AppSwitcherApp } from "../types";

export function AppLinksSection() {
  const apps = useAppSwitcherApps();
  const currentApp = useCurrentApp();

  if (apps.length === 0) {
    return null;
  }

  return (
    <>
      <Divider w="100%" my="sm" />
      <Box px="lg">
        {apps.map((app) => (
          <AppMenuItem
            key={app.id}
            app={app}
            isCurrent={app.id === currentApp}
          />
        ))}
      </Box>
    </>
  );
}

type AppMenuItemProps = {
  app: AppSwitcherApp;
  isCurrent: boolean;
};

function AppMenuItem({ app, isCurrent }: AppMenuItemProps) {
  const handleClick = () => {
    if (app.id === "data-studio") {
      trackDataStudioOpened();
    } else if (app.id === "monitor") {
      trackMonitorOpened();
    }
  };

  if (app.disabledReason != null) {
    return (
      <Tooltip label={app.disabledReason} position="left">
        <Box>
          <Menu.Item leftSection={<Icon name={app.icon} />} disabled>
            {app.name}
          </Menu.Item>
        </Box>
      </Tooltip>
    );
  }

  return (
    <Menu.Item
      component={ForwardRefLink}
      to={app.url}
      leftSection={
        <Icon
          name={isCurrent ? "check_filled" : app.icon}
          c={isCurrent ? "core-brand" : undefined}
        />
      }
      onAuxClick={handleClick}
      onClickCapture={handleClick}
    >
      {app.name}
    </Menu.Item>
  );
}
