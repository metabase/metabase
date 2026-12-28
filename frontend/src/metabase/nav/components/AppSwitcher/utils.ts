import { match } from "ts-pattern";
import { t } from "ttag";

import { prepareInitials } from "metabase/common/utils/user";
import * as Urls from "metabase/urls";
import type { User } from "metabase-types/api";

import type { AppSwitcherApp } from "./types";

export function getCurrentApp(pathname: string): AppSwitcherApp["id"] {
  return match<string, AppSwitcherApp["id"]>(pathname)
    .when(
      (path) => path.startsWith(Urls.admin()),
      () => "admin",
    )
    .when(
      (path) => path.startsWith(Urls.dataStudio()),
      () => "data-studio",
    )
    .when(
      (path) => path.startsWith(Urls.monitor()),
      () => "monitor",
    )
    .when(
      (path) => path.startsWith(Urls.embeddingHub()),
      () => "embedding-hub",
    )
    .otherwise(() => "main");
}

type GetAppSwitcherAppsOpts = {
  canAccessAdminSettings: boolean;
  canAccessDataStudio: boolean;
  canAccessMonitor: boolean;
  canAccessEmbeddingHub: boolean;
  isDefaultWorktree?: boolean;
};

export function getAppSwitcherApps({
  canAccessAdminSettings,
  canAccessDataStudio,
  canAccessMonitor,
  canAccessEmbeddingHub,
  isDefaultWorktree = true,
}: GetAppSwitcherAppsOpts): AppSwitcherApp[] {
  if (
    !canAccessAdminSettings &&
    !canAccessDataStudio &&
    !canAccessMonitor &&
    !canAccessEmbeddingHub
  ) {
    return [];
  }

  const apps = [
    {
      id: "main",
      name: t`Main app`,
      url: Urls.home(),
      icon: "dashboard",
      isVisible: true,
    },
    {
      id: "admin",
      name: t`Admin`,
      url: Urls.admin(),
      icon: "io",
      isVisible: canAccessAdminSettings,
      disabledReason: isDefaultWorktree
        ? undefined
        : t`Admin settings aren't available in a worktree. Leave the worktree first.`,
    },
    {
      id: "data-studio",
      name: t`Data studio`,
      url: Urls.dataStudio(),
      icon: "table",
      isVisible: canAccessDataStudio,
    },
    {
      id: "monitor",
      name: t`Monitor`,
      url: Urls.monitor(),
      icon: "pulse",
      isVisible: canAccessMonitor,
    },
    {
      id: "embedding-hub",
      name: t`Embedding hub`,
      url: Urls.embeddingHub(),
      icon: "embed",
      isVisible: canAccessEmbeddingHub,
    },
  ] satisfies (AppSwitcherApp & { isVisible: boolean })[];

  return apps
    .filter((app) => app.isVisible)
    .map(({ isVisible: _isVisible, ...app }) => app);
}

export function getUserInitials(user: User | null) {
  return user ? prepareInitials(user) : "?";
}
