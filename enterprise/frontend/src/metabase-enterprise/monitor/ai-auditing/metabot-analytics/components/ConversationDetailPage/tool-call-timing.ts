import { t } from "ttag";

import { formatDurationLong } from "metabase/utils/formatting/duration";
import type { ToolCallTiming } from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";

function getStatusLabel(timing: ToolCallTiming): string | null {
  if (timing.status === "skipped") {
    return t`Skipped`;
  }
  return timing.status === "aborted" ? t`Aborted` : null;
}

/**
 * The wait and the run time of a tool call, or its status when it did not run.
 * Null when the call has no end yet.
 */
export function getToolCallTimingDetail(timing: ToolCallTiming): string | null {
  if (timing.status === "skipped" || timing.duration_ms == null) {
    return getStatusLabel(timing);
  }
  const duration = formatDurationLong(timing.duration_ms);
  if (timing.wait_ms == null) {
    return t`Ran for ${duration}`;
  }
  const wait = formatDurationLong(timing.wait_ms);
  return t`Waited ${wait} · Ran for ${duration}`;
}

/**
 * The time from the submit of a tool call to its end, the wait plus the run
 * time, or its status when it did not run. Null when the call has no end yet.
 */
export function getToolCallTimingSummary(
  timing: ToolCallTiming,
): string | null {
  if (timing.status === "skipped" || timing.duration_ms == null) {
    return getStatusLabel(timing);
  }
  const total = formatDurationLong((timing.wait_ms ?? 0) + timing.duration_ms);
  return t`Took ${total}`;
}
