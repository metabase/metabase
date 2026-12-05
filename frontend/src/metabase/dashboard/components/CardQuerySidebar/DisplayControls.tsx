import type { ReactNode } from "react";

import { ActionIcon, Box, Icon, Popover, Select, Text } from "metabase/ui";

import S from "./DisplayTab.module.css";

/** One setting of the Display tab: a main line, and anything it shows under it. */
export function SettingRow({
  children,
  aside,
  below,
}: {
  children: ReactNode;
  aside?: ReactNode;
  below?: ReactNode;
}) {
  return (
    <Box className={S.Row}>
      <Box className={S.RowLine}>
        {children}
        {aside}
      </Box>
      {below}
    </Box>
  );
}

/** The "sliders" button on the right of a setting, with that setting's extra options behind it. */
export function MoreOptions({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <Popover position="bottom-end">
      <Popover.Target>
        <ActionIcon variant="subtle" size="sm" aria-label={label}>
          <Icon name="sliders" size={12} />
        </ActionIcon>
      </Popover.Target>
      <Popover.Dropdown>
        <Box className={S.MoreOptions}>{children}</Box>
      </Popover.Dropdown>
    </Popover>
  );
}

/** An extra option with its name above it. */
export function Option({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <Box>
      <Text className={S.OptionLabel}>{label}</Text>
      {children}
    </Box>
  );
}

export type Choice<Value extends string> = { value: Value; label: string };

/** The small dropdown on the right of a setting. */
export function SmallSelect<Value extends string>({
  label,
  value,
  choices,
  onChange,
}: {
  label: string;
  value: Value;
  choices: readonly Choice<Value>[];
  onChange: (value: Value) => void;
}) {
  return (
    <Select
      className={S.SmallSelect}
      size="sm"
      aria-label={label}
      allowDeselect={false}
      value={value}
      data={[...choices]}
      onChange={(nextValue) => {
        const choice = choices.find((choice) => choice.value === nextValue);
        if (choice != null) {
          onChange(choice.value);
        }
      }}
    />
  );
}
