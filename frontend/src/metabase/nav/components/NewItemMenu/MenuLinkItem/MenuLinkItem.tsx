import type { ReactNode } from "react";

import { ForwardRefLink } from "metabase/common/components/Link";
import { Icon, Menu } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import { useMenuLinkClick } from "./hooks";

type MenuLinkItemProps = {
  to: string;
  icon: IconName;
  children: ReactNode;
};

export function MenuLinkItem({ to, icon, children }: MenuLinkItemProps) {
  const handleClick = useMenuLinkClick();

  return (
    <Menu.Item
      component={ForwardRefLink}
      to={to}
      leftSection={<Icon name={icon} />}
      onClick={handleClick}
    >
      {children}
    </Menu.Item>
  );
}
