import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { LogoIcon } from "metabase/common/components/LogoIcon";
import type { AdminPath } from "metabase/redux/store";
import { Box, Flex, Group } from "metabase/ui";
import * as Urls from "metabase/urls";

import { ADMIN_NAVBAR_HEIGHT } from "../../constants";
import { AppSwitcher } from "../AppSwitcher";

import S from "./AdminNavbar.module.css";
import { AdminNavbarDesktop } from "./AdminNavbarDesktop";
import { AdminNavbarMobile } from "./AdminNavbarMobile";
import { useAdminNavbarShortcuts } from "./hooks";

type AdminNavbarProps = {
  path: string;
  adminPaths: AdminPath[];
};

export function AdminNavbar({
  path: currentPath,
  adminPaths,
}: AdminNavbarProps) {
  useAdminNavbarShortcuts({ adminPaths });

  return (
    <Flex
      component="nav"
      className={S.AdminNavbarRoot}
      data-element-id="navbar-root"
      data-testid="admin-navbar"
      aria-label={t`Navigation bar`}
      align="center"
      justify="space-between"
      h={ADMIN_NAVBAR_HEIGHT}
      bg="navbar-admin"
      fz="0.85rem"
      px="1rem"
      py="0.5rem"
      style={{ zIndex: 4, flexShrink: 0 }}
    >
      <AdminNavbarBrand />
      <AdminNavbarDesktop adminPaths={adminPaths} currentPath={currentPath} />
      <Group gap="0.5rem" ms="auto">
        <AdminNavbarMobile adminPaths={adminPaths} currentPath={currentPath} />
        <AppSwitcher />
      </Group>
    </Flex>
  );
}

function AdminNavbarBrand() {
  return (
    <Flex
      component={Link}
      to={Urls.admin()}
      align="center"
      justify="center"
      miw={32}
      maw="20rem"
      h={32}
      style={{ overflow: "hidden" }}
    >
      <LogoIcon dark />
      <Box
        visibleFrom="lg"
        fw={700}
        ml="1rem"
        // eslint-disable-next-line metabase/no-literal-metabase-strings -- Metabase settings
      >{t`Metabase Admin`}</Box>
    </Flex>
  );
}
