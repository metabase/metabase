import type { RelativeDatePickerValue } from "metabase/date-filters";

export type ShortcutGroup = {
  label?: string;
  columns: number;
  shortcuts: Shortcut[];
};

export type Shortcut = {
  value: RelativeDatePickerValue;
  label: string;
};
