import { useCallback, useEffect, useState } from "react";
import { t } from "ttag";

import { dayjs } from "metabase/dayjs";
import { delay } from "metabase/utils/promise";

import type {
  CleanupRun,
  DataRetention,
  DataRetentionQueryState,
  DataRetentionSettings,
  RetentionPeriod,
} from "./types";

// PROTOTYPE: mocked
const LOAD_DELAY_MS = 800;
const SAVE_DELAY_MS = 600;
const CLEANUP_DELAY_MS = 1500;

// PROTOTYPE: mocked
const QUERY_HISTORY_ROW_COUNTS: Record<RetentionPeriod, number> = {
  "30-days": 48210,
  "90-days": 12480,
  "1-year": 1930,
  forever: 0,
};

// PROTOTYPE: mocked
const AUDIT_LOG_ROW_COUNTS: Record<RetentionPeriod, number> = {
  "30-days": 9120,
  "90-days": 2764,
  "1-year": 310,
  forever: 0,
};

// PROTOTYPE: mocked
// Kept outside the hook so saved changes survive leaving the page and coming back.
let storedDataRetention: DataRetention = {
  settings: {
    cleanupEnabled: true,
    cleanupTime: "02:00",
    reportEmail: "ops@example.com",
    queryHistoryRetention: "90-days",
    auditLogRetention: "1-year",
    cleanupBatchSize: 1000,
    pauseDuringBusinessHours: false,
  },
  lastCleanup: {
    finishedAt: dayjs().subtract(9, "hour").toISOString(),
    deletedRowCount: 3187,
  },
};

type UseMockDataRetentionOpts = {
  shouldFail: boolean;
};

type UseMockDataRetentionResult = {
  state: DataRetentionQueryState;
  saveSettings: (settings: DataRetentionSettings) => Promise<void>;
  runCleanup: () => Promise<CleanupRun>;
};

// PROTOTYPE: mocked
/**
 * Stands in for the data retention endpoints, which don't exist yet. Loads after a short delay, or fails when
 * `shouldFail` is set. `saveSettings` and `runCleanup` only change what's held in memory.
 */
export function useMockDataRetention({
  shouldFail,
}: UseMockDataRetentionOpts): UseMockDataRetentionResult {
  const [state, setState] = useState<DataRetentionQueryState>({
    status: "loading",
  });

  useEffect(() => {
    const timeout = setTimeout(() => {
      setState(
        shouldFail
          ? {
              status: "error",
              error: {
                status: 500,
                data: {
                  message: t`Couldn't load the data retention settings. Refresh the page to try again.`,
                },
              },
            }
          : { status: "loaded", data: storedDataRetention },
      );
    }, LOAD_DELAY_MS);
    return () => clearTimeout(timeout);
  }, [shouldFail]);

  const saveSettings = useCallback(async (settings: DataRetentionSettings) => {
    await delay(SAVE_DELAY_MS);
    storedDataRetention = { ...storedDataRetention, settings };
    setState({ status: "loaded", data: storedDataRetention });
  }, []);

  const runCleanup = useCallback(async () => {
    await delay(CLEANUP_DELAY_MS);
    const { queryHistoryRetention, auditLogRetention } =
      storedDataRetention.settings;
    const lastCleanup: CleanupRun = {
      finishedAt: dayjs().toISOString(),
      deletedRowCount:
        QUERY_HISTORY_ROW_COUNTS[queryHistoryRetention] +
        AUDIT_LOG_ROW_COUNTS[auditLogRetention],
    };
    storedDataRetention = { ...storedDataRetention, lastCleanup };
    setState({ status: "loaded", data: storedDataRetention });
    return lastCleanup;
  }, []);

  return { state, saveSettings, runCleanup };
}
