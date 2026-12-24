import { t } from "ttag";

import { getUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { ActionIcon, Avatar, Icon, Menu } from "metabase/ui";

import { useAppSwitcherApps, useCurrentApp } from "../hooks";
import { getUserInitials } from "../utils";

import S from "./AppSwitcherTarget.module.css";

type AppSwitcherTargetProps = {
  className?: string;
};

export function AppSwitcherTarget({ className }: AppSwitcherTargetProps) {
  const user = useSelector(getUser);
  const apps = useAppSwitcherApps();
  const currentApp = useCurrentApp();

  return (
    <Menu.Target>
      {apps.length > 0 ? (
        <ActionIcon
          variant={currentApp === "admin" ? "on-dark-secondary" : "default"}
          radius="xl"
          aria-label={t`Settings`}
          className={className}
          data-testid="app-switcher-target"
        >
          <Icon name="mode" />
        </ActionIcon>
      ) : (
        <Avatar
          radius="lg"
          size={32}
          className={S.avatar}
          bd="1px solid var(--mb-color-border-neutral)"
          data-testid="app-switcher-target"
        >
          {getUserInitials(user)}
        </Avatar>
      )}
    </Menu.Target>
  );
}
