import cx from "classnames";
import type { MouseEvent, ReactNode } from "react";
import { isValidElement } from "react";

import { EntityIcon } from "metabase/common/components/EntityIcon";
import { ForwardRefLink } from "metabase/common/components/Link";
import { TreeNode } from "metabase/common/components/tree/TreeNode";
import type { IconData } from "metabase/common/utils/icon";
import CS from "metabase/css/core/index.css";
import { Flex, Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "../../sidebar-links.module.css";
import { SidebarItemName } from "../SidebarItemName";
import { SidebarItemNameTooltip } from "../SidebarItemNameTooltip";

function disableImageDragging(e: MouseEvent) {
  // https://www.redips.net/firefox/disable-image-dragging/

  // Also seems to prevent other hickups when dragging items
  // right after having dragged other items
  e.preventDefault();
}

interface SidebarLinkIconProps {
  icon: IconName | IconData;
}

function SidebarLinkIcon({ icon }: SidebarLinkIconProps) {
  const iconProps = typeof icon === "string" ? { name: icon } : icon;
  const hasIconUrl = "iconUrl" in iconProps && iconProps.iconUrl;

  return (
    <TreeNode.IconContainer transparent={false} c="core-brand">
      {hasIconUrl ? (
        <EntityIcon
          name={iconProps.name}
          iconUrl={iconProps.iconUrl}
          size="1rem"
          color="core-brand"
          aria-hidden
        />
      ) : (
        <Icon name={iconProps.name} color={iconProps.color} aria-hidden />
      )}
    </TreeNode.IconContainer>
  );
}

type SidebarLinkProps = {
  children: string;
  url?: string;
  icon?: IconName | IconData;
  left?: ReactNode;
  right?: ReactNode;
  target?: string;
  rel?: string;
  className?: string;
  "aria-label"?: string;
  isSelected?: boolean;
  onClick?: (event: MouseEvent) => void;
};

export function SidebarLink({
  children,
  icon,
  url,
  left = null,
  right = null,
  target,
  rel,
  className,
  "aria-label": ariaLabel,
  isSelected = false,
  onClick,
}: SidebarLinkProps) {
  const content = (
    <>
      {icon && <SidebarLinkIcon icon={icon} />}
      <SidebarItemName>{children}</SidebarItemName>
    </>
  );

  return (
    <TreeNode.Root
      depth={0}
      isSelected={isSelected}
      className={cx(S.nodeRoot, { [S.selected]: isSelected }, className)}
      bdrs="xxs"
      pl="md"
      aria-label={ariaLabel ?? children}
      aria-selected={isSelected}
      onMouseDown={disableImageDragging}
    >
      {isValidElement(left) && <div>{left}</div>}
      <SidebarItemNameTooltip itemName={children}>
        {url ? (
          <Flex
            component={ForwardRefLink}
            className={S.link}
            align="center"
            w="100%"
            miw={0}
            to={url}
            target={target}
            rel={rel}
            onClick={onClick}
          >
            {content}
          </Flex>
        ) : (
          <Flex
            component="button"
            className={cx(S.button, CS.cursorPointer)}
            align="center"
            w="100%"
            miw={0}
            c="inherit"
            fw={700}
            ta="start"
            onClick={onClick}
          >
            {content}
          </Flex>
        )}
      </SidebarItemNameTooltip>
      {isValidElement(right) && <div>{right}</div>}
    </TreeNode.Root>
  );
}
