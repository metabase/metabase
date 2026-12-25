import { type MouseEvent, type ReactNode, useState } from "react";

import { Link, useInRouterContext } from "metabase/router";
import { Menu } from "metabase/ui";
import { hasModifierKeys } from "metabase/utils/keyboard";

const HREF_PLACEHOLDER = "#";

type DashCardSeriesMenuItemProps = {
  name: string;
  icon?: ReactNode;
  getHref?: () => string | undefined;
  onOpen: () => void;
};

export const DashCardSeriesMenuItem = ({
  name,
  icon,
  getHref,
  onOpen,
}: DashCardSeriesMenuItemProps) => {
  const [href, setHref] = useState<string | undefined>(HREF_PLACEHOLDER);
  const isInRouter = useInRouterContext();

  if (!getHref || !isInRouter) {
    return (
      <Menu.Item leftSection={icon} onClick={onOpen}>
        {name}
      </Menu.Item>
    );
  }

  const handleUpdateHref = () => {
    setHref(getHref());
  };

  const handleClick = (event: MouseEvent) => {
    if (event.button === 0 && !hasModifierKeys(event)) {
      event.preventDefault();
      onOpen();
    }
  };

  return (
    <Menu.Item
      component={Link}
      leftSection={icon}
      to={href ?? HREF_PLACEHOLDER}
      onClick={handleClick}
      onFocus={handleUpdateHref}
      onMouseEnter={handleUpdateHref}
    >
      {name}
    </Menu.Item>
  );
};
