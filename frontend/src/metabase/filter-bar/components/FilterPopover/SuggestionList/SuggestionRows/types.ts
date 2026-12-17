import type { IconName } from "metabase-types/api";

import type { SuggestionRow } from "../types";

export type SuggestionHeader = {
  type: "header";
  key: string;
  label: string;
  icon: IconName;
  isCollapsed: boolean;
};

export type SuggestionListRow<T> = {
  row: SuggestionHeader | SuggestionRow<T>;
  isGroupStart: boolean;
  isGroupEnd: boolean;
  hasDivider: boolean;
  isAfterOption: boolean;
  isOpenWithHeader: boolean;
};
