// The backend won't return more than 2,000 rows so in cases where we
// need to communicate or use that, use this constant
export const HARD_ROW_LIMIT = 2000;

// Default of the authenticated `pivot-max-result-rows` setting.
export const DEFAULT_PIVOT_MAX_RESULT_ROWS = 200000;

// Default aggregated query cap when `aggregated-query-row-limit` is unset.
export const DEFAULT_AGGREGATED_ROW_LIMIT = 10000;
