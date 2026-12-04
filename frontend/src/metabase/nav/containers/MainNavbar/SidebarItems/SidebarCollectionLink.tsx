import cx from "classnames";
import type { KeyboardEvent, ReactNode } from "react";
import {
  createContext,
  forwardRef,
  useCallback,
  useContext,
  useEffect,
  useRef,
} from "react";
import { usePrevious } from "react-use";

import { getCollectionIcon } from "metabase/common/collections/utils";
import { ForwardRefLink } from "metabase/common/components/Link";
import { CollectionDropTarget } from "metabase/common/components/dnd/CollectionDropTarget";
import { TreeNode } from "metabase/common/components/tree/TreeNode";
import type { TreeNodeProps } from "metabase/common/components/tree/types";
import CS from "metabase/css/core/index.css";
import { getIsTenantUser } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Flex, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

import { LongItemNameTooltip, SidebarItemName } from "./SidebarItemName";
import S from "./SidebarItems.module.css";

type DroppableProps = {
  hovered: boolean;
  highlighted: boolean;
};

type Props = DroppableProps &
  Omit<TreeNodeProps, "item"> & {
    nonNavigable?: boolean;
    collection: Collection;
  };

const TIME_BEFORE_EXPANDING_ON_HOVER = 600;

/**
 * PROTOTYPE: lets a nav tree put an action at the end of some collection rows
 * (e.g. the other users' collections button on your own personal collection).
 * The shared Tree no longer passes a right section through to its rows.
 */
export const SidebarCollectionRowActionContext = createContext<
  ((collection: Collection) => ReactNode) | null
>(null);

const SidebarCollectionLink = forwardRef<HTMLLIElement, Props>(
  function SidebarCollectionLink(
    {
      collection,
      nonNavigable,
      hovered: isHovered,
      depth,
      onSelect,
      isExpanded,
      isSelected,
      hasChildren,
      onToggleExpand,
    }: Props,
    ref,
  ) {
    const wasHovered = usePrevious(isHovered);
    const timeoutId = useRef<number>(undefined);
    const isTenantUser = useSelector(getIsTenantUser);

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

    const url = Urls.collection(collection);

    const onKeyDown = useCallback(
      (event: KeyboardEvent) => {
        if (!hasChildren) {
          return;
        }
        switch (event.key) {
          case "ArrowRight":
            if (!isExpanded) {
              onToggleExpand();
            }
            break;
          case "ArrowLeft":
            if (isExpanded) {
              onToggleExpand();
            }
            break;
        }
      },
      [isExpanded, hasChildren, onToggleExpand],
    );

    const collectionIcon = getCollectionIcon(collection, { isTenantUser });
    const renderRowAction = useContext(SidebarCollectionRowActionContext);
    // PROTOTYPE: plain folders show as open while expanded.
    const icon =
      isExpanded && collectionIcon.name === "folder"
        ? { ...collectionIcon, name: "folder_open" as const }
        : collectionIcon;

    const content = (
      <>
        <TreeNode.IconContainer transparent={false} className={S.icon}>
          <Icon {...icon} />
        </TreeNode.IconContainer>
        <SidebarItemName>{collection.name}</SidebarItemName>
        {renderRowAction?.(collection)}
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
        // PROTOTYPE: nav items use the regular weight.
        fw={400}
        aria-selected={isSelected}
        onClick={isSelected ? onToggleExpand : undefined}
        ref={ref}
      >
        <TreeNode.ExpandToggleButton
          // PROTOTYPE: the same color as the row's icon (secondary in the tab
          // variants' lists, brand elsewhere and when hovered or selected).
          style={{
            color: "var(--nav-item-icon-color, var(--mb-color-core-brand))",
          }}
          py="xxs"
          pl="xxxs"
          pr={0}
          hidden={!hasChildren}
          onClick={onToggleExpand}
        >
          <TreeNode.ExpandToggleIcon
            isExpanded={isExpanded}
            name="chevronright"
            size={12}
          />
        </TreeNode.ExpandToggleButton>
        <LongItemNameTooltip itemName={collection.name}>
          {nonNavigable ? (
            <Flex
              className={CS.cursorPointer}
              align="center"
              w="100%"
              miw={0}
              onKeyDown={onKeyDown}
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
              to={url}
              onClick={onSelect}
              onKeyDown={onKeyDown}
            >
              {content}
            </Flex>
          )}
        </LongItemNameTooltip>
      </TreeNode.Root>
    );
  },
);

export const DroppableSidebarCollectionLink = forwardRef<
  HTMLLIElement,
  TreeNodeProps
>(function DroppableSidebarCollectionLink(
  { item, ...props }: TreeNodeProps,
  ref,
) {
  // Unjustified type cast. FIXME
  const collection = item as unknown as Collection;

  const link = (droppableProps?: DroppableProps) => (
    <SidebarCollectionLink
      {...props}
      hovered={droppableProps?.hovered ?? false}
      highlighted={droppableProps?.highlighted ?? false}
      collection={collection}
      nonNavigable={item.nonNavigable}
      ref={ref}
    />
  );

  return (
    <div data-testid="sidebar-collection-link-root">
      {item.nonNavigable ? (
        link()
      ) : (
        <CollectionDropTarget collection={collection}>
          {(droppableProps: DroppableProps) => link(droppableProps)}
        </CollectionDropTarget>
      )}
    </div>
  );
});
