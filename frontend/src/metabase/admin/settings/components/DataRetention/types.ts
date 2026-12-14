export const RETENTION_PERIODS = [
  "30-days",
  "90-days",
  "1-year",
  "forever",
] as const;

export type RetentionPeriod = (typeof RETENTION_PERIODS)[number];

export type DataRetentionSettings = {
  cleanupEnabled: boolean;
  /** The hour the daily cleanup starts, as `HH:mm`. */
  cleanupTime: string;
  /** Empty when nobody gets the weekly report. */
  reportEmail: string;
  queryHistoryRetention: RetentionPeriod;
  auditLogRetention: RetentionPeriod;
  cleanupBatchSize: number;
  pauseDuringBusinessHours: boolean;
};

export type DataRetentionFormValues = Omit<
  DataRetentionSettings,
  "cleanupBatchSize"
> & {
  /** `null` while the input is empty. */
  cleanupBatchSize: number | null;
};

export type CleanupRun = {
  finishedAt: string;
  deletedRowCount: number;
};

export type DataRetention = {
  settings: DataRetentionSettings;
  lastCleanup: CleanupRun | null;
};

export type DataRetentionQueryState =
  | { status: "loading" }
  | { status: "error"; error: unknown }
  | { status: "loaded"; data: DataRetention };
