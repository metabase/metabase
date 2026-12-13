import type { MouseEvent, ReactNode } from "react";

import { ForwardRefLink } from "metabase/common/components/Link";
import { useDispatch } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { Icon, Menu } from "metabase/ui";
import { hasModifierKeys } from "metabase/utils/keyboard";
import type { IconName } from "metabase-types/api";

type MenuLinkItemProps = {
  to: string;
  icon: IconName;
  children: ReactNode;
};

export function MenuLinkItem({ to, icon, children }: MenuLinkItemProps) {
  const dispatch = useDispatch();

  const handleClick = (event: MouseEvent) => {
    if (!hasModifierKeys(event)) {
      dispatch(closeNavbar());
    }
  };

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
