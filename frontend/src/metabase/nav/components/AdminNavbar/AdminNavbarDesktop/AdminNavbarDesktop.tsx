import { canAccessSecurityCenter } from "metabase/common/monitor/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { PLUGIN_SECURITY_CENTER } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import type { AdminPath } from "metabase/redux/store";
import { useSetting } from "metabase/settings";
import { Flex } from "metabase/ui";

import { AdminNavLink } from "../../AdminNavLink";
import { AdminNavListItem } from "../../AdminNavListItem";
import { NavbarStoreLink } from "../../NavbarStoreLink";

type AdminNavbarDesktopProps = {
  adminPaths: AdminPath[];
  currentPath: string;
};

export function AdminNavbarDesktop({
  adminPaths,
  currentPath,
}: AdminNavbarDesktopProps) {
  return (
    <Flex visibleFrom="md" align="center" miw={0} flex="1 1 auto" ps="2rem">
      <Flex
        component="ul"
        data-testid="admin-navbar-items"
        gap="0.25rem"
        miw={0}
      >
        {adminPaths.map(({ getName, key, path }) => (
          <AdminNavItem
            key={key}
            name={getName()}
            path={path}
            currentPath={currentPath}
          />
        ))}
        <SecurityCenterNavItem currentPath={currentPath} />
      </Flex>
      <AdminStoreLink />
    </Flex>
  );
}

type AdminNavItemProps = {
  name: string;
  path: string;
  currentPath: string;
};

function AdminNavItem({ name, path, currentPath }: AdminNavItemProps) {
  return (
    <AdminNavListItem path={path} currentPath={currentPath}>
      <AdminNavLink to={path} isSelected={currentPath.startsWith(path)}>
        {name}
      </AdminNavLink>
    </AdminNavListItem>
  );
}

type SecurityCenterNavItemProps = {
  currentPath: string;
};

function SecurityCenterNavItem({ currentPath }: SecurityCenterNavItemProps) {
  const canAccess = useSelector(canAccessSecurityCenter);
  if (!PLUGIN_SECURITY_CENTER.isEnabled || !canAccess) {
    return null;
  }
  return (
    <PLUGIN_SECURITY_CENTER.SecurityCenterNavItem currentPath={currentPath} />
  );
}

function AdminStoreLink() {
  const isAdmin = useSelector(getUserIsAdmin);
  const tokenStatus = useSetting("token-status");
  if (!isAdmin || tokenStatus?.valid) {
    return null;
  }
  return <NavbarStoreLink />;
}
