import { t } from "ttag";

import { QUALITY_CHECK_SCHEDULES, QUALITY_CHECK_TYPES } from "./constants";
import type {
  QualityCheck,
  QualityCheckFilters,
  QualityCheckId,
  QualityCheckRun,
  QualityCheckSchedule,
  QualityCheckStatus,
  QualityCheckType,
} from "./types";

export function getLastRun(check: QualityCheck): QualityCheckRun | undefined {
  return check.runs[0];
}

export function getCheckStatus(check: QualityCheck): QualityCheckStatus {
  return getLastRun(check)?.result ?? "never_run";
}

export function getCheckTypeLabel(type: QualityCheckType): string {
  const labels: Record<QualityCheckType, string> = {
    not_null: t`Not null`,
    unique: t`Unique`,
    freshness: t`Freshness`,
    accepted_values: t`Accepted values`,
    row_count: t`Row count`,
  };
  return labels[type];
}

export function getCheckStatusLabel(status: QualityCheckStatus): string {
  const labels: Record<QualityCheckStatus, string> = {
    passed: t`Passed`,
    failed: t`Failed`,
    warning: t`Warning`,
    never_run: t`Never run`,
  };
  return labels[status];
}

export function getScheduleLabel(schedule: QualityCheckSchedule): string {
  const labels: Record<QualityCheckSchedule, string> = {
    hourly: t`Hourly`,
    daily: t`Daily`,
    weekly: t`Weekly`,
    monthly: t`Monthly`,
  };
  return labels[schedule];
}

export function getCheckTypeOptions() {
  return QUALITY_CHECK_TYPES.map((type) => ({
    value: type,
    label: getCheckTypeLabel(type),
  }));
}

export function getScheduleOptions() {
  return QUALITY_CHECK_SCHEDULES.map((schedule) => ({
    value: schedule,
    label: getScheduleLabel(schedule),
  }));
}

/** An empty list of statuses or types matches every check. */
export function matchesFilters(
  check: QualityCheck,
  filters: QualityCheckFilters,
): boolean {
  const matchesStatus =
    filters.statuses.length === 0 ||
    filters.statuses.includes(getCheckStatus(check));
  const matchesType =
    filters.types.length === 0 || filters.types.includes(check.type);
  return matchesStatus && matchesType;
}

export function matchesSearchQuery(check: QualityCheck, query: string) {
  const normalizedQuery = query.trim().toLowerCase();
  return [
    check.name,
    check.table.display_name,
    check.table.schema,
    check.table.database_name,
  ].some((text) => text.toLowerCase().includes(normalizedQuery));
}

type AdjacentCheckIds = {
  previousCheckId: QualityCheckId | undefined;
  nextCheckId: QualityCheckId | undefined;
};

/** The neighbors of `checkId` in `checkIds`, or none when it isn't in the list. */
export function getAdjacentCheckIds(
  checkIds: QualityCheckId[],
  checkId: QualityCheckId | undefined,
): AdjacentCheckIds {
  const index = checkId === undefined ? -1 : checkIds.indexOf(checkId);
  if (index === -1) {
    return { previousCheckId: undefined, nextCheckId: undefined };
  }
  return {
    previousCheckId: index > 0 ? checkIds[index - 1] : undefined,
    nextCheckId: index < checkIds.length - 1 ? checkIds[index + 1] : undefined,
  };
}
