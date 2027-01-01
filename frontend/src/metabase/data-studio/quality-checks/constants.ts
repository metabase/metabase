export const QUALITY_CHECK_TYPES = [
  "not_null",
  "unique",
  "freshness",
  "accepted_values",
  "row_count",
] as const;

export const QUALITY_CHECK_RESULTS = ["passed", "failed", "warning"] as const;

export const QUALITY_CHECK_STATUSES = [
  ...QUALITY_CHECK_RESULTS,
  "never_run",
] as const;

export const QUALITY_CHECK_SCHEDULES = [
  "hourly",
  "daily",
  "weekly",
  "monthly",
] as const;

export const QUALITY_CHECK_NAME_MAX_LENGTH = 100;
