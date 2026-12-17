import { match } from "ts-pattern";

import { Combobox, Ellipsified, Flex, Icon, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { SuggestionRow, VisibleGroup } from "../types";

import S from "./SuggestionRows.module.css";

type GroupHeaderProps = {
  value: string;
  label: string;
  icon: IconName;
  isCollapsed: boolean;
  onHover: () => void;
};

const GroupHeader = ({
  value,
  label,
  icon,
  isCollapsed,
  onHover,
}: GroupHeaderProps) => (
  <Combobox.Option
    className={S.option}
    value={value}
    mb={isCollapsed ? 0 : "sm"}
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

type GroupRowProps<T> = {
  row: SuggestionRow<T>;
  onHover: () => void;
};

const GroupRow = <T,>({ row, onHover }: GroupRowProps<T>) =>
  match(row)
    .with({ type: "label" }, ({ label }) => (
      <Ellipsified fz="sm" lh="sm" c="text-secondary" px="sm" py="xs">
        {label}
      </Ellipsified>
    ))
    .with({ type: "item" }, ({ key, label, icon, hint }) => (
      <Combobox.Option className={S.option} value={key} onMouseEnter={onHover}>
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
  onHover: (key: string) => void;
};

export const SuggestionRows = <T,>({
  groups,
  onHover,
}: SuggestionRowsProps<T>) => (
  <Combobox.Options className={S.items} p={0}>
    {groups.map((group) => {
      const isOpenWithHeader = Boolean(group.header) && !group.isCollapsed;
      return (
        <Combobox.Group
          key={group.key}
          px="lg"
          pt="md"
          pb={isOpenWithHeader ? "xl" : "md"}
        >
          {group.header && (
            <GroupHeader
              value={group.key}
              label={group.header.label}
              icon={group.header.icon}
              isCollapsed={group.isCollapsed}
              onHover={() => onHover(group.key)}
            />
          )}
          {group.rows.map((row) => (
            <GroupRow
              key={row.key}
              row={row}
              onHover={() => onHover(row.key)}
            />
          ))}
        </Combobox.Group>
      );
    })}
  </Combobox.Options>
);
