import { useVirtualizer } from "@tanstack/react-virtual";
import cx from "classnames";
import {
  type KeyboardEvent,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { PLUGIN_CONFORMANCE_SYNC } from "metabase/plugins";
import { Box, Flex, Icon, Skeleton, rem } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { ConformanceGroupId, TableId } from "metabase-types/api";

import { TYPE_ICONS } from "../constants";
import type { FlatItem, TreePath } from "../types";
import { hasChildren } from "../utils";

import { BulkTableVisibilityToggle } from "./BulkTableVisibilityToggle";
import S from "./Results.module.css";
import { TableVisibilityToggle } from "./TableVisibilityToggle";

const VIRTUAL_OVERSCAN = 5;
const ITEM_MIN_HEIGHT = 32; // items can vary in size because of text wrapping
const INDENT_OFFSET = 18;

interface Props {
  items: FlatItem[];
  path: TreePath;
  reload?: (path: TreePath) => void;
  selectedIndex?: number;
  toggle?: (key: string, value?: boolean) => void;
  withMassToggle?: boolean;
  onItemClick?: (path: TreePath) => void;
  onSelectedIndexChange?: (index: number) => void;
}

export function Results({
  items,
  path,
  reload,
  selectedIndex,
  toggle,
  withMassToggle,
  onItemClick,
  onSelectedIndexChange,
}: Props) {
  const [activeTableId, setActiveTableId] = useState(path.tableId);
  const [activeGroupId, setActiveGroupId] = useState(path.groupId);
  const ref = useRef<HTMLDivElement>(null);

  // picking a database or schema keeps the open table active, so only a newly opened table changes it
  useEffect(() => {
    if (path.tableId != null) {
      setActiveTableId(path.tableId);
      setActiveGroupId(path.groupId);
    }
  }, [path.tableId, path.groupId]);

  const virtual = useVirtualizer({
    count: items.length,
    getScrollElement: () => ref.current,
    overscan: VIRTUAL_OVERSCAN,
    estimateSize: () => ITEM_MIN_HEIGHT,
  });

  const virtualItems = virtual.getVirtualItems();

  useEffect(
    function scrollActiveTableIntoView() {
      if (path.tableId === undefined) {
        return;
      }
      const index = items.findIndex((item) =>
        path.groupId != null
          ? item.type === "table-group" && item.value?.groupId === path.groupId
          : item.type === "table" && item.value?.tableId === path.tableId,
      );
      if (index === -1) {
        return;
      }

      virtual.scrollToIndex(index);
    },
    [path.tableId, path.groupId, items, virtual],
  );

  useEffect(
    function measureItemsWhenTheyChange() {
      const { startIndex = 0, endIndex = 0 } = virtual.range ?? {};
      for (let idx = startIndex; idx <= endIndex; idx++) {
        virtual.measureElement(
          ref.current?.querySelector(`[data-index='${idx}']`),
        );
      }
    },
    [items, virtual],
  );

  useEffect(() => {
    // sync the selected index by focusing the corresponding item,
    // but only when the user is not currently typing in the search input
    if (document.activeElement?.tagName !== "INPUT") {
      document
        .querySelector<HTMLAnchorElement>(`[data-index='${selectedIndex}']`)
        ?.focus();
    }
  }, [selectedIndex]);

  return (
    <Box ref={ref} px="xxl" pb="xl" className={S.results}>
      <Box style={{ height: virtual.getTotalSize() }}>
        {virtualItems.map(({ start, index }) => {
          const item = items[index];
          const {
            value,
            type,
            isExpanded,
            isEmpty,
            key,
            level,
            parent,
            disabled,
          } = item;
          const isActive = getIsItemActive(item, activeTableId, activeGroupId);
          const interactive = !disabled && !isEmpty;
          const parentIndex = items.findIndex((item) => item.key === parent);
          const children = items.filter((item) => item.parent === key);
          const hasTableChildren = children.some(
            (child) => child.type === "table",
          );

          const handleItemSelect = (open?: boolean) => {
            if (!interactive) {
              return;
            }

            if (type === "table-group") {
              setActiveTableId(value?.tableId);
              setActiveGroupId(value?.groupId);
              if (value) {
                onItemClick?.(value);
              }
              return;
            }

            toggle?.(key, open);

            if (type === "schema-group") {
              return;
            }

            if (value && (!isExpanded || type === "table")) {
              onItemClick?.(value);
            }

            if (type === "table") {
              setActiveTableId(value?.tableId);
              setActiveGroupId(undefined);
            }
          };

          function itemByIndex(index: number) {
            return ref.current?.querySelector<HTMLAnchorElement>(
              `[data-index='${index}']`,
            );
          }

          const handleKeyDown = (event: KeyboardEvent<HTMLElement>) => {
            if (typeof selectedIndex === "number") {
              // If there is a selected index externally
              // don't handle the key events
              return;
            }
            if (event.code === "ArrowDown") {
              // focus the next item in the list
              // does not wrap at around
              itemByIndex(index + 1)?.focus();
              event.preventDefault();
            }
            if (event.code === "ArrowUp") {
              // focus the previous item in the list
              // does not wrap at around
              itemByIndex(index - 1)?.focus();
              event.preventDefault();
            }
            if (event.code === "ArrowLeft") {
              if (isExpanded && hasChildren(type)) {
                // when expanded, close the item
                toggle?.(key, false);
              } else {
                // when already closed, go to parent node
                itemByIndex(parentIndex)?.focus();
              }
              event.preventDefault();
            }
            if (event.code === "ArrowRight") {
              if (!isExpanded) {
                // expand the item
                if (hasChildren(type)) {
                  handleItemSelect(true);
                }
              } else {
                // go to first child
                itemByIndex(index + 1)?.focus();
              }
              event.preventDefault();
            }

            if (
              interactive &&
              (event.code === "Space" || event.code === "Enter")
            ) {
              // toggle the current item
              handleItemSelect();
              event.preventDefault();
            }
          };

          return (
            <Flex
              component={ForwardRefLink}
              key={key}
              aria-selected={isActive}
              align="center"
              justify="space-between"
              gap="sm"
              className={cx(
                S.item,
                S[type === "table-group" ? "table" : type],
                {
                  [S.active]: isActive,
                  [S.selected]: selectedIndex === index,
                },
              )}
              data-index={index}
              data-open={isExpanded}
              tabIndex={interactive ? 0 : -1}
              style={{
                top: start,
                marginLeft: level * INDENT_OFFSET,
                pointerEvents: interactive ? undefined : "none",
              }}
              to={getItemUrl(item)}
              data-testid="tree-item"
              data-type={type}
              data-group-id={
                item.type === "table-group" ? item.value.groupId : undefined
              }
              onKeyDown={handleKeyDown}
              onClick={(event) => {
                event.preventDefault();
                handleItemSelect();
              }}
              onFocus={() => onSelectedIndexChange?.(index)}
              ref={virtual.measureElement}
            >
              <Flex align="center" mih={ITEM_MIN_HEIGHT} py="xxs" w="100%">
                <Flex align="flex-start" gap="xxs" w="100%">
                  <Flex align="center" gap="xxs">
                    {hasChildren(type) && !isEmpty && (
                      <Icon
                        name="chevronright"
                        size={10}
                        c="text-secondary"
                        className={cx(S.chevron, {
                          [S.expanded]: isExpanded,
                        })}
                      />
                    )}

                    {!isEmpty && (
                      <Icon name={TYPE_ICONS[type]} className={S.icon} />
                    )}
                  </Flex>

                  <ItemLabel item={item} isActive={isActive} />
                </Flex>
              </Flex>

              {withMassToggle &&
                type === "database" &&
                value?.databaseId !== undefined &&
                hasTableChildren &&
                !disabled && (
                  <BulkTableVisibilityToggle
                    className={S.massVisibilityToggle}
                    tables={children.flatMap((child) =>
                      child.type === "table" && child.table != null
                        ? [child.table]
                        : [],
                    )}
                    onUpdate={() => reload?.(value)}
                  />
                )}

              {withMassToggle &&
                type === "schema" &&
                value?.schemaName !== undefined &&
                hasTableChildren &&
                !disabled && (
                  <BulkTableVisibilityToggle
                    className={S.massVisibilityToggle}
                    tables={children.flatMap((child) =>
                      child.type === "table" && child.table != null
                        ? [child.table]
                        : [],
                    )}
                    onUpdate={() => reload?.(value)}
                  />
                )}

              {type === "table" &&
                value?.tableId !== undefined &&
                item.table &&
                !disabled && (
                  <TableVisibilityToggle
                    className={cx(S.visibilityToggle, {
                      [S.hidden]: item.table.visibility_type == null,
                    })}
                    table={item.table}
                    onUpdate={() => reload?.(value)}
                  />
                )}
            </Flex>
          );
        })}
      </Box>
    </Box>
  );
}

function getIsItemActive(
  item: FlatItem,
  activeTableId: TableId | undefined,
  activeGroupId: ConformanceGroupId | undefined,
): boolean {
  if (item.type === "table-group") {
    return activeGroupId != null && item.value?.groupId === activeGroupId;
  }
  return (
    item.type === "table" &&
    activeGroupId == null &&
    item.value?.tableId === activeTableId
  );
}

function getItemUrl({ type, value }: FlatItem): string {
  const isTable = type === "table" || type === "table-group";
  return Urls.dataModel({
    databaseId: value?.databaseId,
    schemaName: type === "schema" || isTable ? value?.schemaName : undefined,
    tableId: isTable ? value?.tableId : undefined,
    groupId: type === "table-group" ? value?.groupId : undefined,
    fieldId: undefined,
  });
}

function ItemLabel({ item, isActive }: { item: FlatItem; isActive: boolean }) {
  if (item.isLoading) {
    return <Loading />;
  }

  if (item.type === "schema-group" || item.type === "table-group") {
    return (
      <Box
        className={S.label}
        c={isActive ? undefined : "text-secondary"}
        data-testid="tree-item-label"
        pl="sm"
      >
        {item.label}
        <Box component="span" data-testid="group-count">
          {` · ${item.countLabel}`}
        </Box>
      </Box>
    );
  }

  if (item.isEmpty) {
    return (
      <Box
        className={S.label}
        c="text-secondary"
        data-testid="empty-placeholder"
        pl="1.25rem"
      >
        {t`Empty`}
      </Box>
    );
  }

  const isMutedTable =
    item.type === "table" &&
    item.table != null &&
    item.table.visibility_type != null &&
    !isActive;

  return (
    <Box
      className={S.label}
      c={isMutedTable ? "text-secondary" : undefined}
      data-testid="tree-item-label"
      pl="sm"
    >
      {item.label}
      {item.type === "table" && item.table != null && (
        <PLUGIN_CONFORMANCE_SYNC.ClosedTableIcon table={item.table} />
      )}
    </Box>
  );
}

function Loading() {
  const width = useMemo(() => 20 + Math.random() * 80, []);

  return (
    <Skeleton
      data-testid="loading-placeholder"
      height={rem(16)}
      width={`${width}%`}
      radius="xs"
    />
  );
}
