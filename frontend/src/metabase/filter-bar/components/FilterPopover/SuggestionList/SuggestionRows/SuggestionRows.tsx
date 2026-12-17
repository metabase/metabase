import { useVirtualizer } from "@tanstack/react-virtual";
import { useEffect, useMemo, useRef } from "react";
import { match } from "ts-pattern";

import { Box, Combobox, Ellipsified, Flex, Icon, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { SuggestionRow, VisibleGroup } from "../types";

import S from "./SuggestionRows.module.css";
import type { SuggestionHeader } from "./types";
import { getListRows } from "./utils";

const ESTIMATED_ROW_HEIGHT = 33;
const DEFAULT_OVERSCAN = 10;

type GroupHeaderProps = {
  value: string;
  label: string;
  icon: IconName;
  isCollapsed: boolean;
  isSelected: boolean;
  onHover: () => void;
};

const GroupHeader = ({
  value,
  label,
  icon,
  isCollapsed,
  isSelected,
  onHover,
}: GroupHeaderProps) => (
  <Combobox.Option
    className={S.option}
    value={value}
    selected={isSelected}
    aria-selected={isSelected}
    aria-expanded={!isCollapsed}
    onMouseEnter={onHover}
  >
    <Flex align="center" gap="sm" flex={1} miw={0}>
      <Icon name={icon} className={S.groupIcon} />
      <Ellipsified fw="bold" flex={1}>
        {label}
      </Ellipsified>
      <Icon name={isCollapsed ? "chevronright" : "chevrondown"} size={12} />
    </Flex>
  </Combobox.Option>
);

type ListRowProps<T> = {
  row: SuggestionHeader | SuggestionRow<T>;
  isSelected: boolean;
  onHover: () => void;
};

const ListRow = <T,>({ row, isSelected, onHover }: ListRowProps<T>) =>
  match(row)
    .with({ type: "header" }, ({ key, label, icon, isCollapsed }) => (
      <GroupHeader
        value={key}
        label={label}
        icon={icon}
        isCollapsed={isCollapsed}
        isSelected={isSelected}
        onHover={onHover}
      />
    ))
    .with({ type: "label" }, ({ label }) => (
      <Ellipsified fz="sm" lh="sm" c="text-secondary" px="sm" py="xs">
        {label}
      </Ellipsified>
    ))
    .with({ type: "item" }, ({ key, label, icon, hint }) => (
      <Combobox.Option
        className={S.option}
        value={key}
        selected={isSelected}
        aria-selected={isSelected}
        onMouseEnter={onHover}
      >
        <Flex align="center" gap="sm" flex={1} miw={0}>
          {icon && <Icon name={icon} />}
          <Ellipsified flex={1}>{label}</Ellipsified>
          {hint && <Text className={S.hint}>{hint}</Text>}
        </Flex>
      </Combobox.Option>
    ))
    .exhaustive();

type SuggestionRowsProps<T> = {
  groups: readonly VisibleGroup<T>[];
  selectedKey: string | null;
  onHover: (key: string) => void;
};

export const SuggestionRows = <T,>({
  groups,
  selectedKey,
  onHover,
}: SuggestionRowsProps<T>) => {
  const listRef = useRef<HTMLDivElement>(null);
  const rows = useMemo(() => getListRows(groups), [groups]);
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => listRef.current,
    getItemKey: (index) => rows[index].row.key,
    estimateSize: () => ESTIMATED_ROW_HEIGHT,
    overscan: Number(process.env.OVERSCAN) || DEFAULT_OVERSCAN,
  });
  const selectedRowIndex = rows.findIndex(({ row }) => row.key === selectedKey);

  useEffect(() => {
    if (selectedRowIndex >= 0) {
      virtualizer.scrollToIndex(selectedRowIndex);
    }
  }, [virtualizer, selectedRowIndex]);

  return (
    <Combobox.Options ref={listRef} className={S.items} p={0}>
      <Box className={S.rows} h={virtualizer.getTotalSize()}>
        {virtualizer.getVirtualItems().map(({ index, key, start }) => {
          const { row, ...position } = rows[index];
          return (
            <Box
              key={key}
              ref={virtualizer.measureElement}
              data-index={index}
              className={S.row}
              style={{ transform: `translateY(${start}px)` }}
              mod={{
                "group-start": position.isGroupStart,
                "group-end": position.isGroupEnd,
                divider: position.hasDivider,
                "after-option": position.isAfterOption,
                "open-with-header": position.isOpenWithHeader,
                "expanded-header": row.type === "header" && !row.isCollapsed,
              }}
            >
              <ListRow
                row={row}
                isSelected={row.key === selectedKey}
                onHover={() => onHover(row.key)}
              />
            </Box>
          );
        })}
      </Box>
    </Combobox.Options>
  );
};
