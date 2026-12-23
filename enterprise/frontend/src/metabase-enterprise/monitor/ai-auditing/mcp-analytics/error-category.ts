import { t } from "ttag";

/** Values of `v_mcp_tool_calls.error_category`, as the backend's `error-categories` stores them. */
type McpErrorCategory =
  | "invalid_arguments"
  | "invalid_usage"
  | "invalid_query"
  | "query_failed"
  | "not_found"
  | "permission_denied"
  | "insufficient_scope"
  | "feature_unavailable"
  | "unsupported_client"
  | "unknown_tool"
  | "internal_error";

function getErrorCategoryLabels(): Partial<Record<string, string>> {
  return {
    invalid_arguments: t`Invalid arguments`,
    invalid_usage: t`Invalid usage`,
    invalid_query: t`Invalid query`,
    query_failed: t`Query failed`,
    not_found: t`Not found`,
    permission_denied: t`Permission denied`,
    insufficient_scope: t`Insufficient scope`,
    feature_unavailable: t`Feature unavailable`,
    unsupported_client: t`Unsupported client`,
    unknown_tool: t`Unknown tool`,
    internal_error: t`Internal error`,
  } satisfies Record<McpErrorCategory, string>;
}

/**
 * The label for a stored `error_category`, or null when there is none (a successful call). A value
 * this frontend doesn't know yet is shown as stored, so a category added on the backend still shows.
 */
export function getErrorCategoryLabel(value: unknown): string | null {
  if (value == null || value === "") {
    return null;
  }
  const stored = String(value);
  return getErrorCategoryLabels()[stored] ?? stored;
}

/**
 * The label for an `error_category` in the errors breakdown, where every row is a failed call. Calls
 * recorded before categories existed have none, and group as "Unclassified".
 */
export function getErrorCategoryChartLabel(value: unknown): string {
  return getErrorCategoryLabel(value) ?? t`Unclassified`;
}
