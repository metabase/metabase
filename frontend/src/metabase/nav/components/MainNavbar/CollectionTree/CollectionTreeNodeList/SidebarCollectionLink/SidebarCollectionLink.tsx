import cx from "classnames";
import type { KeyboardEvent, MouseEvent } from "react";
import { forwardRef } from "react";
import { t } from "ttag";

import { getCollectionIcon } from "metabase/common/collections/utils";
import { ForwardRefLink } from "metabase/common/components/Link";
import { CollectionDropTarget } from "metabase/common/components/dnd/CollectionDropTarget";
import { TreeNode } from "metabase/common/components/tree/TreeNode";
import CS from "metabase/css/core/index.css";
import { getIsTenantUser, getUserId } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";
import { Flex, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";

import S from "../../../../../sidebar-links.module.css";
import { SidebarItemName } from "../../../../SidebarItemName";
import { SidebarItemNameTooltip } from "../../../../SidebarItemNameTooltip";
import type { NavbarCollection } from "../../../types";

import { useExpandOnHover } from "./hooks";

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
>(function SidebarCollectionLink(
  {
    collection,
    depth,
    isSelected,
    isExpanded,
    hasChildren,
    onSelect,
    onToggleExpand,
    onPointerEnter,
    onPointerLeave,
  },
  ref,
) {
  return (
    <div
      data-testid="sidebar-collection-link-root"
      onPointerEnter={onPointerEnter}
      onPointerLeave={onPointerLeave}
    >
      {collection.non_navigable ? (
        <SidebarCollectionLinkContent
          collection={collection}
          depth={depth}
          isSelected={isSelected}
          isExpanded={isExpanded}
          hasChildren={hasChildren}
          isHovered={false}
          onSelect={onSelect}
          onToggleExpand={onToggleExpand}
          ref={ref}
        />
      ) : (
        <CollectionDropTarget collection={collection}>
          {({ hovered }: { hovered: boolean }) => (
            <SidebarCollectionLinkContent
              collection={collection}
              depth={depth}
              isSelected={isSelected}
              isExpanded={isExpanded}
              hasChildren={hasChildren}
              isHovered={hovered}
              onSelect={onSelect}
              onToggleExpand={onToggleExpand}
              ref={ref}
            />
          )}
        </CollectionDropTarget>
      )}
    </div>
  );
});

type SidebarCollectionLinkContentProps = {
  collection: NavbarCollection;
  depth: number;
  isSelected: boolean;
  isExpanded: boolean;
  hasChildren: boolean;
  isHovered: boolean;
  onSelect: () => void;
  onToggleExpand: () => void;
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
  const isRemoteSyncEnabled = useSetting("git-sync-enabled") === true;
  const isRemoteSyncMarkOfficial =
    useSetting("git-sync-mark-official") === true;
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

  useExpandOnHover({ isHovered, isExpanded, onToggleExpand });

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
        <Icon
          name={icon.name}
          color={icon.color}
          tooltip={icon.tooltip}
          aria-hidden
        />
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
      <SidebarItemNameTooltip itemName={name}>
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
      </SidebarItemNameTooltip>
    </TreeNode.Root>
  );
});
