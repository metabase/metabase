import type { ReactNode } from "react";

import { Link } from "metabase/common/components/Link";
import { Box } from "metabase/ui";

import S from "./AdminNavLink.module.css";

type AdminNavLinkProps = {
  to: string;
  children?: ReactNode;
  isSelected?: boolean;
  isInMobileNav?: boolean;
};

export function AdminNavLink({
  to,
  children,
  isSelected,
  isInMobileNav,
}: AdminNavLinkProps) {
  return (
    <Box
      component={Link}
      to={to}
      className={S.AdminNavLink}
      data-selected={isSelected || undefined}
      bg={isSelected ? "navbar-admin-inverse" : undefined}
      style={{ overflow: isInMobileNav ? "visible" : "hidden" }}
    >
      {children}
    </Box>
  );
}
