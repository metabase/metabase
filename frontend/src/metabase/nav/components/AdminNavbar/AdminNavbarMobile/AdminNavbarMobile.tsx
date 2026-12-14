import { useClickOutside, useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { canAccessSecurityCenter } from "metabase/common/monitor/selectors";
import { PLUGIN_SECURITY_CENTER } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import type { AdminPath } from "metabase/redux/store";
import { ActionIcon, Flex, Group, Icon } from "metabase/ui";

import { ADMIN_NAVBAR_HEIGHT } from "../../../constants";
import { AdminNavLink } from "../../AdminNavLink";

type AdminNavbarMobileProps = {
  adminPaths: AdminPath[];
  currentPath: string;
};

export function AdminNavbarMobile({
  adminPaths,
  currentPath,
}: AdminNavbarMobileProps) {
  const [isOpen, { toggle, close }] = useDisclosure();
  const ref = useClickOutside(close);

  return (
    <Group ref={ref} hiddenFrom="md" gap="0.5rem" align="center">
      <ActionIcon
        onClick={toggle}
        variant="on-dark-secondary"
        aria-label={t`Toggle navigation`}
        aria-expanded={isOpen}
      >
        <Icon name="burger" />
      </ActionIcon>
      {isOpen && (
        <Flex
          component="ul"
          aria-label={t`Navigation links`}
          direction="column"
          ta="right"
          p="lg"
          gap="sm"
          miw="12rem"
          pos="fixed"
          top={ADMIN_NAVBAR_HEIGHT}
          right={0}
          bg="navbar-admin"
          mah={`calc(100vh - ${ADMIN_NAVBAR_HEIGHT})`}
          bdrs="0 0 0 0.5rem"
          style={{ overflowY: "auto" }}
        >
          {adminPaths.map(({ getName, key, path }) => (
            <AdminNavLink
              key={key}
              to={path}
              isSelected={currentPath.startsWith(path)}
              isInMobileNav
            >
              {getName()}
            </AdminNavLink>
          ))}
          <SecurityCenterMobileNavItem currentPath={currentPath} />
        </Flex>
      )}
    </Group>
  );
}

type SecurityCenterMobileNavItemProps = {
  currentPath: string;
};

function SecurityCenterMobileNavItem({
  currentPath,
}: SecurityCenterMobileNavItemProps) {
  const canAccess = useSelector(canAccessSecurityCenter);
  if (!PLUGIN_SECURITY_CENTER.isEnabled || !canAccess) {
    return null;
  }
  return (
    <PLUGIN_SECURITY_CENTER.SecurityCenterMobileNavItem
      currentPath={currentPath}
    />
  );
}
