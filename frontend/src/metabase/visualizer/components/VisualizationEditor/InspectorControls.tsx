import cx from "classnames";
import type { ReactNode } from "react";

import { Box, Text, TextInputBlurChange } from "metabase/ui";

import S from "./InspectorControls.module.css";

/**
 * PROTOTYPE: one block of settings in a tab of the settings panel, with a
 * line under it. `flush` removes the space above and joins it to the block
 * before it.
 */
export function InspectorSection({
  children,
  flush = false,
  withBorder = true,
  fill = false,
}: {
  children: ReactNode;
  flush?: boolean;
  withBorder?: boolean;
  /** The section is at least as tall as the panel. */
  fill?: boolean;
}) {
  return (
    <Box
      className={cx(S.Section, {
        [S.flush]: flush,
        [S.withBorder]: withBorder,
        [S.fill]: fill,
      })}
    >
      {children}
    </Box>
  );
}

/** PROTOTYPE: a small bold label with the controls it names under it. */
export function InspectorGroup({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <Box className={S.Group}>
      <Text className={S.GroupLabel}>{label}</Text>
      {children}
    </Box>
  );
}

export type SegmentOption<T> = {
  value: T;
  label: string;
  /** With an icon, the segment is taller and the label goes under the icon. */
  icon?: ReactNode;
};

/**
 * PROTOTYPE: the new segmented control. The segments share the width; when
 * they have icons and don't fit, they wrap to the next row.
 */
export function InspectorSegmentedControl<T>({
  value,
  options,
  onChange,
  label,
}: {
  value: T | undefined;
  options: readonly SegmentOption<T>[];
  onChange: (value: T) => void;
  /** For screen readers: what the control sets. */
  label: string;
}) {
  const hasIcons = options.some((option) => option.icon != null);

  return (
    <Box
      className={cx(S.SegmentedControl, { [S.withIcons]: hasIcons })}
      role="radiogroup"
      aria-label={label}
    >
      {options.map((option) => (
        <button
          key={String(option.value)}
          type="button"
          role="radio"
          aria-checked={option.value === value}
          className={S.Segment}
          onClick={() => onChange(option.value)}
        >
          {option.icon}
          <span className={S.SegmentLabel}>{option.label}</span>
        </button>
      ))}
    </Box>
  );
}

/** PROTOTYPE: a number field; the change applies on blur or Enter. */
export function InspectorNumberInput({
  value,
  onChange,
  label,
  placeholder,
}: {
  value: number | undefined;
  /** `undefined` when the field is emptied. */
  onChange: (value: number | undefined) => void;
  label?: string;
  placeholder?: string;
}) {
  return (
    <TextInputBlurChange
      type="number"
      w="100%"
      label={label}
      placeholder={placeholder}
      value={value ?? ""}
      onBlurChange={(event) => {
        const text = event.target.value.trim();
        const number = Number(text);
        onChange(text === "" || Number.isNaN(number) ? undefined : number);
      }}
    />
  );
}
