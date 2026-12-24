import { KBarProvider, useKBar, useRegisterActions } from "kbar";
import { type PropsWithChildren, useMemo } from "react";
import { t } from "ttag";

import { getPerformanceAdminPaths } from "metabase/admin/performance/constants/complex";
import { getUserIsAdmin } from "metabase/current-user";
import { PaletteShortcutProvider } from "metabase/palette/components/PaletteShortcutProvider";
import type { PaletteAction } from "metabase/palette/types";
import { PLUGIN_CACHING } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getAdminPaths } from "metabase/selectors/admin";
import { useSetting } from "metabase/settings";

export const AppKBarProvider = ({ children }: PropsWithChildren) => (
  <KBarProvider>
    <PaletteShortcutProvider>
      <AppPaletteActions />
      {children}
    </PaletteShortcutProvider>
  </KBarProvider>
);

const AppPaletteActions = () => {
  const isAdmin = useSelector(getUserIsAdmin);
  const adminPaths = useSelector(getAdminPaths);
  const areAiFeaturesEnabled = useSetting("ai-features-enabled?") !== false;
  const { searchQuery } = useKBar((state) => ({
    searchQuery: state.searchQuery,
  }));
  const hasQuery = searchQuery.trim().length > 0;

  const adminActions = useMemo<PaletteAction[]>(() => {
    const adminSubpaths = isAdmin
      ? getPerformanceAdminPaths(PLUGIN_CACHING.getTabMetadata())
      : [];

    const canAccessMcpSettings =
      areAiFeaturesEnabled && adminPaths.some((path) => path.key === "metabot");
    const mcpActions: PaletteAction[] = canAccessMcpSettings
      ? [
          {
            id: "admin-page-metabot-mcp",
            name: `${t`AI`} - ${t`MCP`}`,
            icon: "gear",
            perform: () => {},
            section: "admin",
            extra: {
              href: "/admin/metabot/mcp",
            },
          },
        ]
      : [];

    const adminPageActions = [...adminPaths, ...adminSubpaths].map(
      (adminPath): PaletteAction => ({
        id: `admin-page-${adminPath.key}`,
        name: adminPath.getName(),
        icon: "gear",
        perform: () => {},
        section: "admin",
        extra: {
          href: adminPath.path,
        },
      }),
    );

    return [...adminPageActions, ...mcpActions];
  }, [isAdmin, adminPaths, areAiFeaturesEnabled]);

  useRegisterActions(hasQuery ? adminActions : [], [adminActions, hasQuery]);

  return null;
};
