import { useCallback, useEffect, useState } from "react";

import { delay } from "metabase/utils/promise";

import {
  MOCK_LOAD_DELAY_MS,
  MOCK_MUTATION_DELAY_MS,
  MOCK_RUN_DELAY_MS,
  MOCK_SERVER_ERROR,
  createMockQualityChecks,
  createMockRun,
} from "../mocks";
import type {
  CreateQualityCheckRequest,
  QualityCheck,
  QualityCheckId,
  UpdateQualityCheckRequest,
} from "../types";

export const MOCK_MODES = ["empty", "error"] as const;

export type MockMode = (typeof MOCK_MODES)[number];

const NO_CHECKS: QualityCheck[] = [];

type UseMockQualityChecksResult = {
  /** Empty until the first load finishes */
  checks: QualityCheck[];
  isLoading: boolean;
  error: unknown;
  runningCheckIds: ReadonlySet<QualityCheckId>;
  createCheck: (request: CreateQualityCheckRequest) => Promise<void>;
  updateCheck: (
    id: QualityCheckId,
    request: UpdateQualityCheckRequest,
  ) => Promise<void>;
  runCheck: (id: QualityCheckId) => Promise<void>;
  deleteCheck: (id: QualityCheckId) => Promise<void>;
};

// PROTOTYPE: mocked
/**
 * Stands in for the quality checks API: the list loads after a short delay,
 * and mutations only change this hook's state.
 *
 * `mockMode` forces a state that sample data can't reach: `empty` loads no
 * checks, and `error` fails the load and every create.
 */
export function useMockQualityChecks(
  mockMode: MockMode | undefined,
): UseMockQualityChecksResult {
  const [checks, setChecks] = useState<QualityCheck[]>();
  const [error, setError] = useState<unknown>();
  const [runningCheckIds, setRunningCheckIds] = useState<
    ReadonlySet<QualityCheckId>
  >(() => new Set());

  useEffect(() => {
    setChecks(undefined);
    setError(undefined);
    const timeoutId = setTimeout(() => {
      if (mockMode === "error") {
        setError(MOCK_SERVER_ERROR);
      } else {
        setChecks(mockMode === "empty" ? [] : createMockQualityChecks());
      }
    }, MOCK_LOAD_DELAY_MS);
    return () => clearTimeout(timeoutId);
  }, [mockMode]);

  const createCheck = useCallback(
    async (request: CreateQualityCheckRequest) => {
      await delay(MOCK_MUTATION_DELAY_MS);
      if (mockMode === "error") {
        throw MOCK_SERVER_ERROR;
      }
      setChecks((checks = []) => {
        const id = Math.max(0, ...checks.map((check) => check.id)) + 1;
        return [{ ...request, id, runs: [] }, ...checks];
      });
    },
    [mockMode],
  );

  const updateCheck = useCallback(
    async (id: QualityCheckId, request: UpdateQualityCheckRequest) => {
      // Applied before the delay, like an optimistic update, so a control bound to the check doesn't snap back.
      setChecks((checks) =>
        checks?.map((check) =>
          check.id === id ? { ...check, ...request } : check,
        ),
      );
      await delay(MOCK_MUTATION_DELAY_MS);
    },
    [],
  );

  const runCheck = useCallback(async (id: QualityCheckId) => {
    setRunningCheckIds((ids) => new Set(ids).add(id));
    await delay(MOCK_RUN_DELAY_MS);
    setChecks((checks) =>
      checks?.map((check) =>
        check.id === id
          ? { ...check, runs: [createMockRun(check.type), ...check.runs] }
          : check,
      ),
    );
    setRunningCheckIds((ids) => {
      const nextIds = new Set(ids);
      nextIds.delete(id);
      return nextIds;
    });
  }, []);

  const deleteCheck = useCallback(async (id: QualityCheckId) => {
    await delay(MOCK_MUTATION_DELAY_MS);
    setChecks((checks) => checks?.filter((check) => check.id !== id));
  }, []);

  return {
    checks: checks ?? NO_CHECKS,
    isLoading: checks === undefined && error === undefined,
    error,
    runningCheckIds,
    createCheck,
    updateCheck,
    runCheck,
    deleteCheck,
  };
}
