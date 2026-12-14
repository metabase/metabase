import { P, match } from "ts-pattern";
import { c, msgid, ngettext, t } from "ttag";

import { dayjs } from "metabase/dayjs";
import { formatNumber } from "metabase/utils/formatting";

import {
  type CleanupRun,
  type DataRetentionFormValues,
  type DataRetentionSettings,
  RETENTION_PERIODS,
  type RetentionPeriod,
} from "./types";

const HOURS_PER_DAY = 24;
const CLEANUP_TIME_FORMAT = "HH:mm";

type SelectOption<T extends string = string> = {
  value: T;
  label: string;
};

export function getRetentionPeriodLabel(period: RetentionPeriod): string {
  return match(period)
    .with("30-days", () => t`30 days`)
    .with("90-days", () => t`90 days`)
    .with("1-year", () => t`1 year`)
    .with("forever", () => t`Forever`)
    .exhaustive();
}

export function getRetentionPeriodOptions(): SelectOption<RetentionPeriod>[] {
  return RETENTION_PERIODS.map((period) => ({
    value: period,
    label: getRetentionPeriodLabel(period),
  }));
}

/** One option per hour of the day, labeled in the current locale's time format. */
export function getCleanupTimeOptions(): SelectOption[] {
  return Array.from({ length: HOURS_PER_DAY }, (_, hour) => {
    const time = dayjs().startOf("day").hour(hour);
    return {
      value: time.format(CLEANUP_TIME_FORMAT),
      label: time.format("LT"),
    };
  });
}

/** Sums up the advanced options for the collapsed card, or `undefined` when there's nothing to sum up. */
export function getAdvancedDescription({
  cleanupBatchSize,
  pauseDuringBusinessHours,
}: Pick<
  DataRetentionFormValues,
  "cleanupBatchSize" | "pauseDuringBusinessHours"
>): string | undefined {
  return match({ cleanupBatchSize, pauseDuringBusinessHours })
    .with(
      { cleanupBatchSize: P.number, pauseDuringBusinessHours: true },
      ({ cleanupBatchSize }) => {
        const rowCount = formatNumber(cleanupBatchSize);
        return ngettext(
          msgid`Deletes ${rowCount} row per batch, and pauses during business hours.`,
          `Deletes ${rowCount} rows per batch, and pauses during business hours.`,
          cleanupBatchSize,
        );
      },
    )
    .with({ cleanupBatchSize: P.number }, ({ cleanupBatchSize }) => {
      const rowCount = formatNumber(cleanupBatchSize);
      return ngettext(
        msgid`Deletes ${rowCount} row per batch.`,
        `Deletes ${rowCount} rows per batch.`,
        cleanupBatchSize,
      );
    })
    .with(
      { pauseDuringBusinessHours: true },
      () => t`Pauses during business hours.`,
    )
    .otherwise(() => undefined);
}

/** Says what a cleanup run with these settings deletes, or `null` when it would delete nothing. */
export function getCleanupConfirmationMessage({
  queryHistoryRetention,
  auditLogRetention,
}: Pick<DataRetentionSettings, "queryHistoryRetention" | "auditLogRetention">):
  | string
  | null {
  return match({ queryHistoryRetention, auditLogRetention })
    .with(
      { queryHistoryRetention: "forever", auditLogRetention: "forever" },
      () => null,
    )
    .with({ auditLogRetention: "forever" }, ({ queryHistoryRetention }) => {
      const period = getRetentionPeriodLabel(queryHistoryRetention);
      return c("{0} is a length of time, like '90 days'")
        .t`Query history older than ${period} will be deleted. This can't be undone.`;
    })
    .with({ queryHistoryRetention: "forever" }, ({ auditLogRetention }) => {
      const period = getRetentionPeriodLabel(auditLogRetention);
      return c("{0} is a length of time, like '90 days'")
        .t`Audit logs older than ${period} will be deleted. This can't be undone.`;
    })
    .otherwise(({ queryHistoryRetention, auditLogRetention }) => {
      const queryHistoryPeriod = getRetentionPeriodLabel(queryHistoryRetention);
      const auditLogPeriod = getRetentionPeriodLabel(auditLogRetention);
      return c("{0} and {1} are lengths of time, like '90 days'")
        .t`Query history older than ${queryHistoryPeriod} and audit logs older than ${auditLogPeriod} will be deleted. This can't be undone.`;
    });
}

export function getLastCleanupMessage(lastCleanup: CleanupRun | null): string {
  if (lastCleanup === null) {
    return t`No cleanup has run yet.`;
  }
  const relativeTime = dayjs(lastCleanup.finishedAt).fromNow();
  const rowCount = formatNumber(lastCleanup.deletedRowCount);
  return ngettext(
    msgid`The last cleanup finished ${relativeTime} and deleted ${rowCount} row.`,
    `The last cleanup finished ${relativeTime} and deleted ${rowCount} rows.`,
    lastCleanup.deletedRowCount,
  );
}

export function getDeletedRowsMessage(deletedRowCount: number): string {
  const rowCount = formatNumber(deletedRowCount);
  return ngettext(
    msgid`Deleted ${rowCount} row`,
    `Deleted ${rowCount} rows`,
    deletedRowCount,
  );
}
