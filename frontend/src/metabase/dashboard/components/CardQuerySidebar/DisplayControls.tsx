import cx from "classnames";
import type { ReactNode } from "react";

import { PrototypeIcon } from "metabase/prototype";
import { ActionIcon, Box, Popover, Select, Text } from "metabase/ui";

import S from "./DisplayTab.module.css";

/**
 * One setting of the style panel: a line as tall as the others, with a switch or a name on the
 * left and an extra control on the right. `below` is what the setting shows under its line.
 */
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
        {typeof children === "string" ? (
          <Text className={S.RowLabel}>{children}</Text>
        ) : (
          children
        )}
        {aside}
      </Box>
      {below != null && below !== false && (
        <Box className={S.RowBelow}>{below}</Box>
      )}
    </Box>
  );
}

/** A block of the style panel with a small grey name or a bold heading on top. */
export function Section({
  label,
  heading,
  className,
  children,
}: {
  label?: string;
  heading?: string;
  className?: string;
  children: ReactNode;
}) {
  return (
    <Box className={cx(S.Section, className)}>
      {label != null && <Text className={S.SectionLabel}>{label}</Text>}
      {heading != null && <Text className={S.Heading}>{heading}</Text>}
      {children}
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
        <ActionIcon
          className={S.MoreButton}
          variant="subtle"
          aria-label={label}
        >
          <PrototypeIcon name="sliders_small" size={12} />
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
      aria-label={label}
      allowDeselect={false}
      value={value}
      data={[...choices]}
      rightSection={<PrototypeIcon name="expand_small" size={12} />}
      rightSectionWidth={24}
      rightSectionPointerEvents="none"
      comboboxProps={{ width: "max-content", position: "bottom-end" }}
      onChange={(nextValue) => {
        const choice = choices.find((choice) => choice.value === nextValue);
        if (choice != null) {
          onChange(choice.value);
        }
      }}
    />
  );
}
