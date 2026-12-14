import cx from "classnames";
import type { KeyboardEvent, MouseEvent } from "react";
import { forwardRef, useEffect, useRef } from "react";
import { usePrevious } from "react-use";
import { t } from "ttag";

import { getCollectionIcon } from "metabase/common/collections/utils";
import { ForwardRefLink } from "metabase/common/components/Link";
import { CollectionDropTarget } from "metabase/common/components/dnd/CollectionDropTarget";
import { TreeNode } from "metabase/common/components/tree/TreeNode";
import CS from "metabase/css/core/index.css";
import { getIsTenantUser, getUserId } from "metabase/current-user";
import type { NavbarCollection } from "metabase/nav/types";
import { useSelector } from "metabase/redux";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
} from "metabase/settings";
import { Flex, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";

import { LongItemNameTooltip, SidebarItemName } from "./SidebarItemName";
import S from "./SidebarItems.module.css";

const TIME_BEFORE_EXPANDING_ON_HOVER = 600;

type SidebarCollectionLinkProps = {
  collection: NavbarCollection;
  depth: number;
  isSelected: boolean;
  isExpanded: boolean;
  hasChildren: boolean;
  onSelect: () => void;
  onToggleExpand: () => void;
  onPointerEnter?: () => void;
  onPointerLeave?: () => void;
};

export const SidebarCollectionLink = forwardRef<
  HTMLLIElement,
  SidebarCollectionLinkProps
>(function SidebarCollectionLink(props, ref) {
  return (
    <div
      data-testid="sidebar-collection-link-root"
      onPointerEnter={props.onPointerEnter}
      onPointerLeave={props.onPointerLeave}
    >
      {props.collection.non_navigable ? (
        <SidebarCollectionLinkContent {...props} isHovered={false} ref={ref} />
      ) : (
        <CollectionDropTarget collection={props.collection}>
          {({ hovered }: { hovered: boolean }) => (
            <SidebarCollectionLinkContent
              {...props}
              isHovered={hovered}
              ref={ref}
            />
          )}
        </CollectionDropTarget>
      )}
    </div>
  );
});

type SidebarCollectionLinkContentProps = SidebarCollectionLinkProps & {
  isHovered: boolean;
};

const SidebarCollectionLinkContent = forwardRef<
  HTMLLIElement,
  SidebarCollectionLinkContentProps
>(function SidebarCollectionLinkContent(
  {
    collection,
    depth,
    isSelected,
    isExpanded,
    hasChildren,
    isHovered,
    onSelect,
    onToggleExpand,
  },
  ref,
) {
  const userId = useSelector(getUserId);
  const isTenantUser = useSelector(getIsTenantUser);
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isRemoteSyncMarkOfficial = useSelector(getIsRemoteSyncMarkOfficial);
  const wasHovered = usePrevious(isHovered);
  const timeoutId = useRef<number>(undefined);
  const name =
    collection.personal_owner_id != null &&
    collection.personal_owner_id === userId
      ? t`Your personal collection`
      : collection.name;
  const icon = getCollectionIcon(collection, {
    isTenantUser,
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
  });

  useEffect(() => {
    const justHovered = !wasHovered && isHovered;

    if (justHovered && !isExpanded) {
      timeoutId.current = window.setTimeout(() => {
        if (isHovered) {
          onToggleExpand();
        }
      }, TIME_BEFORE_EXPANDING_ON_HOVER);
    }

    return () => clearTimeout(timeoutId.current);
  }, [wasHovered, isHovered, isExpanded, onToggleExpand]);

  const handleToggleClick = (event: MouseEvent) => {
    event.stopPropagation();
    onToggleExpand();
  };

  const handleKeyDown = (event: KeyboardEvent) => {
    const shouldToggle =
      hasChildren &&
      ((event.key === "ArrowRight" && !isExpanded) ||
        (event.key === "ArrowLeft" && isExpanded));
    if (shouldToggle) {
      onToggleExpand();
    }
  };

  const content = (
    <>
      <TreeNode.IconContainer transparent={false} c="core-brand">
        <Icon {...icon} aria-hidden />
      </TreeNode.IconContainer>
      <SidebarItemName>{name}</SidebarItemName>
    </>
  );

  return (
    <TreeNode.Root
      role="treeitem"
      depth={depth}
      isSelected={isSelected}
      className={cx(S.nodeRoot, {
        [S.selected]: isSelected,
        [S.dropTarget]: isHovered,
      })}
      bdrs="xxs"
      aria-label={name}
      aria-selected={isSelected}
      onClick={isSelected ? onToggleExpand : undefined}
      ref={ref}
    >
      <TreeNode.ExpandToggleButton
        c="core-brand"
        py="xxs"
        pl="xxxs"
        pr={0}
        hidden={!hasChildren}
        aria-label={isExpanded ? t`Collapse` : t`Expand`}
        onClick={handleToggleClick}
      >
        <TreeNode.ExpandToggleIcon
          isExpanded={isExpanded}
          name="chevronright"
          size={12}
          aria-hidden
        />
      </TreeNode.ExpandToggleButton>
      <LongItemNameTooltip itemName={name}>
        {collection.non_navigable ? (
          <Flex
            className={CS.cursorPointer}
            align="center"
            w="100%"
            miw={0}
            onKeyDown={handleKeyDown}
          >
            {content}
          </Flex>
        ) : (
          <Flex
            component={ForwardRefLink}
            className={S.link}
            align="center"
            w="100%"
            miw={0}
            to={Urls.collection(collection)}
            onClick={onSelect}
            onKeyDown={handleKeyDown}
          >
            {content}
          </Flex>
        )}
      </LongItemNameTooltip>
    </TreeNode.Root>
  );
});
