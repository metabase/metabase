export const TASK_POLLING_INTERVAL_MS = 1000;

// Sync leaves out the schemas whose names start with this, so replacement tables get no table metadata.
export const TABLE_REMAPPING_SCHEMA_PREFIX = "mb__isolation__";

// The backend refuses a longer name: PostgreSQL would shorten it.
export const TABLE_REMAPPING_SCHEMA_MAX_LENGTH = 63;
