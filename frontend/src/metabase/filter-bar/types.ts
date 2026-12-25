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

/** Runs `exit` now, after the user confirms, or never. Without `ask`, only an unchanged editor exits. */
export type ExternalEditorExitGuard = (
  exit: () => void,
  options: { ask: boolean },
) => void;

export type ExternalEditorPreview<F> =
  | { type: "ok"; tree: FilterTree<F> }
  | { type: "target-lost" }
  | { type: "invalid" };

export type ExternalEditorProps<F> = {
  editor: string;
  filter?: F;
  column?: FilterColumn;
  /** The filters of the edited tree with `filter` in place, without changing the Bar */
  previewChange: (filter: F) => ExternalEditorPreview<F>;
  onChange: (filter: F) => void;
  /** `refocus: false` leaves the focus where it is, e.g. in another editor */
  onClose: (options?: { refocus?: boolean }) => void;
  /** Set when the editor was picked from the column list, to return to it */
  onBack?: () => void;
  exitGuard: Ref<ExternalEditorExitGuard>;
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

export type FilterBarTreeAdapter<F> = {
  columnGroups: () => readonly ColumnGroup<F>[];
  operators: (column: FilterColumn) => readonly FilterOperatorGroup[];
  toFilter: (parts: FilterParts) => F | null;
  toPill: (filter: F) => PillContent;
  formatValues: (parts: FilterParts) => string;
  renderExternalEditor?: (props: ExternalEditorProps<F>) => ReactNode;
  renderValuePicker?: (props: ValuePickerProps<F>) => ReactNode;
};

export type FilterBarAdapter<F> = {
  tree: (index: number) => FilterBarTreeAdapter<F>;
  /** Wraps the content of the popover and lives as long as the popover is open */
  PopoverContext?: ComponentType<PropsWithChildren>;
  /** External editors that the host shows outside the popover, e.g. with a portal */
  detachedEditors?: readonly string[];
};

export type FilterBarHandle<F> = {
  setValue: (trees: FilterTrees<F>) => void;
  focus: () => void;
  /** Runs `action` once the open external editor, if any, exits, e.g. before the host hides the Bar */
  runAfterEditorExit: (action: () => void) => void;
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
