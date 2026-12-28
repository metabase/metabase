import type { MouseEvent } from "react";

import { ForwardRefLink } from "metabase/common/components/Link";
import { Icon, Menu, Tooltip } from "metabase/ui";

import type { AnalysisKindInfo } from "./analysis-kinds";

type AnalysisKindMenuItemProps = {
  kindInfo: AnalysisKindInfo;
  to: string;
  unavailableReason?: string;
  itemRef?: (element: HTMLElement | null) => void;
  onClick?: (event: MouseEvent) => void;
};

export const AnalysisKindMenuItem = ({
  kindInfo: { name, icon },
  to,
  unavailableReason,
  itemRef,
  onClick,
}: AnalysisKindMenuItemProps) => {
  if (unavailableReason !== undefined) {
    return (
      <Tooltip label={unavailableReason} position="left">
        {/* Not `disabled`, which would stop the events the tooltip opens on. */}
        <Menu.Item
          ref={itemRef}
          aria-disabled
          data-disabled
          closeMenuOnClick={false}
          leftSection={<Icon name={icon} />}
        >
          {name}
        </Menu.Item>
      </Tooltip>
    );
  }
  return (
    <Menu.Item
      ref={itemRef}
      component={ForwardRefLink}
      to={to}
      onClick={onClick}
      leftSection={<Icon name={icon} />}
    >
      {name}
    </Menu.Item>
  );
};
