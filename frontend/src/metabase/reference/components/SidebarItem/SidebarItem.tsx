import cx from "classnames";
import { memo } from "react";

import { Link } from "metabase/common/components/Link";
import { useLocation } from "metabase/router";
import * as Urls from "metabase/urls";
import type { IconName } from "metabase-types/api";

import { LabelIcon } from "../LabelIcon";
import S from "../Sidebar.module.css";

type SidebarItemProps = {
  name: string;
  sidebar?: string;
  icon: IconName | `#${string}`;
  href: string;
  onClick?: () => void;
};

const SidebarItemInner = ({
  name,
  sidebar,
  icon,
  href,
  onClick,
}: SidebarItemProps) => {
  const { pathname } = useLocation();
  const currentPath = Urls.stripSlugs(pathname);
  const itemPath = Urls.stripSlugs(href);
  const isSelected =
    currentPath === itemPath || currentPath.startsWith(`${itemPath}/`);

  return (
    <li>
      <Link
        to={href}
        className={cx(S.item, { [S.selected]: isSelected })}
        aria-current={isSelected ? "page" : undefined}
        onClick={onClick}
      >
        <LabelIcon className={S.icon} icon={icon} />
        <span className={S.name}>{sidebar || name}</span>
      </Link>
    </li>
  );
};

export const SidebarItem = memo(SidebarItemInner);
