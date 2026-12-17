import type { IconName } from "metabase-types/api";

export type SuggestionItem<T> = {
  type: "item";
  key: string;
  label: string;
  icon?: IconName;
  hint?: string;
  value: T;
};

export type SuggestionLabel = { type: "label"; key: string; label: string };

export type SuggestionRow<T> = SuggestionItem<T> | SuggestionLabel;

export type SuggestionGroup<T> = {
  key: string;
  header?: { label: string; icon: IconName };
  rows: readonly SuggestionRow<T>[];
};

export type VisibleGroup<T> = SuggestionGroup<T> & { isCollapsed: boolean };

export type SuggestionOption<T> =
  | { type: "header"; key: string }
  | SuggestionItem<T>;
