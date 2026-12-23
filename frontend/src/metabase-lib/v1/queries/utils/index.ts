// The backend won't return more than 2,000 rows so in cases where we
// need to communicate or use that, use this constant
export const HARD_ROW_LIMIT = 2000;

// The same default for queries with aggregated output
export const HARD_AGGREGATED_ROW_LIMIT = 10000;
