import type { NotificationRunStatus, SortDirection } from "metabase-types/api";

export const SORT_COLUMN_VALUES = [
  "name",
  "url",
  "creator_name",
  "last_delivery",
] as const;

export const DEFAULT_SORT_COLUMN = "last_delivery";
export const DEFAULT_SORT_DIRECTION: SortDirection = "desc";

export const LAST_DELIVERY_STATUS_VALUES: NotificationRunStatus[] = [
  "successful",
  "failing",
];

/** Values of the `?mock=` query param, which forces the list's empty or error state. */
export const MOCK_MODES = ["empty", "error"] as const;
