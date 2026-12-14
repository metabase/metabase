import cx from "classnames";
import type { MouseEvent, ReactNode } from "react";

import type { IconData } from "metabase/common/utils/icon";
import CS from "metabase/css/core/index.css";
import { Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import { SidebarLink } from "../../../SidebarLink";

import S from "./SidebarDraggableLink.module.css";

type SidebarDraggableLinkProps = {
  children: string;
  url?: string;
  icon?: IconName | IconData;
  right?: ReactNode;
  target?: string;
  rel?: string;
  className?: string;
  isSelected?: boolean;
  isDraggable?: boolean;
  isDragging: boolean;
  onClick?: (event: MouseEvent) => void;
};

export function SidebarDraggableLink({
  children,
  url,
  icon,
  right,
  target,
  rel,
  className,
  isSelected,
  isDraggable,
  isDragging,
  onClick,
}: SidebarDraggableLinkProps) {
  return (
    <SidebarLink
      url={url}
      icon={icon}
      right={right}
      target={target}
      rel={rel}
      className={cx(S.draggable, { [S.dragging]: isDragging }, className)}
      left={
        isDraggable && (
          <Icon
            className={cx(S.dragIcon, CS.cursorGrab)}
            name="grabber"
            aria-hidden
            pos="absolute"
            left={2}
            top="50%"
          />
        )
      }
      isSelected={isSelected}
      onClick={onClick}
    >
      {children}
    </SidebarLink>
  );
}
