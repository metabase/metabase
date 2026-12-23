import cx from "classnames";
import { type KeyboardEvent, forwardRef, useMemo } from "react";
import { t } from "ttag";

import { TreeNode } from "metabase/common/components/tree/TreeNode";
import type { TreeNodeProps } from "metabase/common/components/tree/types";
import CS from "metabase/css/core/index.css";
import { SidebarItemName } from "metabase/nav/components/SidebarItemName";
import { SidebarItemNameTooltip } from "metabase/nav/components/SidebarItemNameTooltip";
import NavS from "metabase/nav/sidebar-links.module.css";
import { Flex, Icon, Tooltip } from "metabase/ui";
import { useGetRemoteSyncChangeDiffQuery } from "metabase-enterprise/api";
import type { RemoteSyncDirtyItem } from "metabase-types/api";

import { EditorAvatar } from "../EditorAvatars";
import { getLineCounts } from "../utils";

import S from "./ChangesTree.module.css";
import type { ChangesTreeNodeData, ChangesTreeNodeItem } from "./utils";

// The width of an icon and the gap after it, so that an icon lines up with the name of its parent
const INDENT = "(1rem + 2 * var(--mantine-spacing-xxs))";

const TOOLTIP_DELAY_MS = 500;

/** A row of the changes tree, looking like a collection in the main navigation. */
export const ChangesTreeNode = forwardRef<
  HTMLLIElement,
  TreeNodeProps<ChangesTreeNodeData>
>(function ChangesTreeNode(
  {
    item,
    depth,
    hasChildren,
    isExpanded,
    isSelected,
    onSelect,
    onToggleExpand,
  },
  ref,
) {
  const handleKeyDown = (event: KeyboardEvent) => {
    const shouldToggle =
      hasChildren &&
      ((event.key === "ArrowRight" && !isExpanded) ||
        (event.key === "ArrowLeft" && isExpanded));
    if (shouldToggle) {
      onToggleExpand();
    }
  };

  return (
    <TreeNode.Root
      ref={ref}
      role="treeitem"
      depth={depth}
      isSelected={isSelected}
      className={cx(NavS.nodeRoot, { [NavS.selected]: isSelected })}
      bdrs="xxs"
      pl={`calc(${depth} * ${INDENT})`}
      fw={400}
      aria-label={item.name}
      aria-selected={isSelected}
      aria-expanded={hasChildren ? isExpanded : undefined}
    >
      <TreeNode.ExpandToggleButton
        c="text-secondary"
        py="xxs"
        pl="xxxs"
        pr={0}
        hidden={!hasChildren}
        tabIndex={-1}
        aria-label={isExpanded ? t`Collapse` : t`Expand`}
        onClick={onToggleExpand}
      >
        <TreeNode.ExpandToggleIcon
          isExpanded={isExpanded}
          name="chevronright"
          size={12}
          aria-hidden
        />
      </TreeNode.ExpandToggleButton>
      <SidebarItemNameTooltip itemName={item.name} openDelay={TOOLTIP_DELAY_MS}>
        <Flex
          component="button"
          type="button"
          className={cx(NavS.button, CS.cursorPointer)}
          align="center"
          w="100%"
          miw={0}
          c="text-primary"
          ta="start"
          onClick={hasChildren ? onToggleExpand : onSelect}
          onKeyDown={handleKeyDown}
        >
          <TreeNode.IconContainer transparent={false} c="icon-primary">
            <NodeIcon item={item} />
          </TreeNode.IconContainer>
          <SidebarItemName>{item.name}</SidebarItemName>
        </Flex>
      </SidebarItemNameTooltip>
    </TreeNode.Root>
  );
});

type NodeIconProps = {
  item: ChangesTreeNodeItem;
};

function NodeIcon({ item }: NodeIconProps) {
  if (item.data?.change) {
    return <FileIcon change={item.data.change} />;
  }
  if (item.data?.editor) {
    return <EditorAvatar editor={item.data.editor} className={S.avatar} />;
  }
  return typeof item.icon === "string" ? (
    <Icon name={item.icon} aria-hidden />
  ) : (
    <Icon {...item.icon} aria-hidden />
  );
}

type FileIconProps = {
  change: RemoteSyncDirtyItem;
};

function FileIcon({ change }: FileIconProps) {
  switch (useDiffKind(change)) {
    case "additions":
      return (
        <Tooltip label={t`Only additions`} openDelay={TOOLTIP_DELAY_MS}>
          <Icon
            name="file_added"
            c="feedback-positive"
            aria-label={t`Only additions`}
          />
        </Tooltip>
      );
    case "deletions":
      return (
        <Tooltip label={t`Only deletions`} openDelay={TOOLTIP_DELAY_MS}>
          <Icon
            name="file_removed"
            c="feedback-negative"
            aria-label={t`Only deletions`}
          />
        </Tooltip>
      );
    case "mixed":
      return (
        <Tooltip
          label={t`Additions and deletions`}
          openDelay={TOOLTIP_DELAY_MS}
        >
          <Icon
            name="file_changed"
            c="text-secondary"
            aria-label={t`Additions and deletions`}
          />
        </Tooltip>
      );
    case "unknown":
      return <Icon name="file_changed" c="text-secondary" aria-hidden />;
  }
}

type DiffKind = "additions" | "deletions" | "mixed" | "unknown";

function useDiffKind({ key, sync_status }: RemoteSyncDirtyItem): DiffKind {
  // The list of changes has no line counts, and only an updated file needs its diff to tell
  const { data: diff } = useGetRemoteSyncChangeDiffQuery(
    { key },
    { skip: sync_status !== "update" },
  );

  return useMemo(() => {
    switch (sync_status) {
      case "create":
        return "additions";
      case "delete":
      case "removed":
        return "deletions";
      case "update": {
        const { added, removed } = getLineCounts(
          diff?.before ?? null,
          diff?.after ?? null,
        );
        if (added === 0 && removed === 0) {
          return "unknown";
        }
        if (removed === 0) {
          return "additions";
        }
        return added === 0 ? "deletions" : "mixed";
      }
    }
  }, [sync_status, diff]);
}
