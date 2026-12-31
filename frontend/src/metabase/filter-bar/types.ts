import type { ComponentType, PropsWithChildren, ReactNode, Ref } from "react";

import type { IconName } from "metabase-types/api";

import type { FilterTree, FilterTrees } from "./model/tree";

export type { FilterTree, FilterTrees };

export type FilterColumn = {
  /** The same for every read of the same column */
  key: string;
  value: unknown;
  label: string;
  icon: IconName;
  /** When set, picking the column opens this external editor instead of a draft */
  editor?: string;
};

/**
 * - none, single, range, multi: typed in the Bar, optionally helped by the value picker
 * - picker: entered only in the value picker, which steals focus from the Bar while open
 */
export type ValueKind = "none" | "single" | "range" | "multi" | "picker";

export type FilterOperator = {
  operator: string;
  /** Shown in the pill */
  displayName: string;
  /** Shown in the operator list instead of displayName, e.g. "Before…" for "before" */
  menuLabel?: string;
  symbol?: string;
  valueKind: ValueKind;
  /** Styled like a value in a complete pill, for operators that carry their value, e.g. "is today" */
  displayAsValue?: boolean;
};

export type FilterOperatorGroup = readonly FilterOperator[];

export type FilterParts = {
  column: FilterColumn;
  operator: FilterOperator;
  values: readonly unknown[];
};

type PartsPillContent = { type: "parts"; parts: FilterParts };
type OpaquePillContent = {
  type: "opaque";
  displayName: string;
  icon: IconName;
  editor?: string;
};
export type PillContent = PartsPillContent | OpaquePillContent;

export type ColumnItem<F> =
  | {
      type: "column";
      column: FilterColumn;
      /** label used in the suggestion list; if not given, `column.label` is used */
      label?: string;
      targetTree?: number;
    }
  | { type: "filter"; filter: F; label: string; icon: IconName }
  | {
      type: "externalEditor";
      editor: string;
      label: string;
      icon: IconName;
      targetTree?: number;
    };

export type ColumnSection<F> = {
  label?: string;
  items: readonly ColumnItem<F>[];
};

export type ColumnGroup<F> = {
  header?: { label: string; icon: IconName };
  sections: readonly ColumnSection<F>[];
};

export type ExternalEditorProps<F> = {
  editor: string;
  filter?: F;
  isLocked: boolean;
  column?: FilterColumn;
  onChange: (filter: F) => void;
  onClose: () => void;
};

export type KeyHandler = (event: KeyboardEvent) => boolean;

export type ValuePickerProps<F> = {
  parts: FilterParts;
  otherFilters?: FilterTree<F>;
  query: string;
  inputIndex: number;
  keys: Ref<KeyHandler>;
  onChange: (change: {
    values: readonly unknown[];
    inputIndex?: number;
    shouldCommit: boolean;
  }) => void;
  onApply: () => void;
  /** Takes the draft back to the operator list */
  onBack: () => void;
};

export type IsFilterLocked<F> = (
  filter: F,
  treeFilters: readonly F[],
) => boolean;

export type FilterBarTreeAdapter<F> = {
  columnGroups: () => readonly ColumnGroup<F>[];
  operators: (column: FilterColumn) => readonly FilterOperatorGroup[];
  toFilter: (parts: FilterParts) => F | null;
  toPill: (filter: F) => PillContent;
  formatValues: (parts: FilterParts) => string;
  /**
   * When true, the pill can be edited (while keeping its constraint) but not
   * removed or switched to another column. `treeFilters` holds the live filters in this tree.
   */
  isLockedFilter: IsFilterLocked<F>;
  renderExternalEditor?: (props: ExternalEditorProps<F>) => ReactNode;
  renderValuePicker?: (props: ValuePickerProps<F>) => ReactNode;
};

export type FilterBarAdapter<F> = {
  tree: (index: number) => FilterBarTreeAdapter<F>;
  /** Wraps the content of the popover and lives as long as the popover is open */
  PopoverContext?: ComponentType<PropsWithChildren>;
};

export type FilterBarHandle<F> = {
  setValue: (trees: FilterTrees<F>) => void;
  focus: () => void;
};

export type FilterBarProps<F> = {
  defaultValue?: FilterTrees<F>;
  onChange: (trees: FilterTrees<F>) => void;
  adapter: FilterBarAdapter<F>;
  autoFocus?: boolean;
  /** Key the host focuses the Bar with, shown in the hint of an empty Bar */
  focusHotkey?: string;
  ref?: Ref<FilterBarHandle<F>>;
};

export const isPartsPillContent = (
  content: PillContent,
): content is PartsPillContent => content.type === "parts";

export const isOpaquePillContent = (
  content: PillContent,
): content is OpaquePillContent => content.type === "opaque";
