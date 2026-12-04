import type { MouseEvent, ReactNode } from "react";
import { t } from "ttag";

import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { Menu } from "metabase/ui";

type HttpActionRowMenuProps = {
  name: string;
  children: ReactNode;
};

// The dropdown is portaled, but React still bubbles its clicks to the row, which opens the action.
const stopRowClick = (event: MouseEvent) => event.stopPropagation();

export function HttpActionRowMenu({ name, children }: HttpActionRowMenuProps) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <MoreMenuButton
          aria-label={t`${name} options`}
          onClick={stopRowClick}
        />
      </Menu.Target>
      <Menu.Dropdown onClick={stopRowClick}>{children}</Menu.Dropdown>
    </Menu>
  );
}
