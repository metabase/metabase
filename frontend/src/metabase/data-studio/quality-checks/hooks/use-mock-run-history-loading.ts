import { useEffect, useState } from "react";

import { MOCK_MUTATION_DELAY_MS } from "../mocks";
import type { QualityCheckId } from "../types";

// PROTOTYPE: mocked
/**
 * Stands in for the request that loads one check's run history: `true` for a
 * short while after `checkId` changes.
 */
export function useMockRunHistoryLoading(checkId: QualityCheckId): boolean {
  const [loadedCheckId, setLoadedCheckId] = useState<QualityCheckId>();

  useEffect(() => {
    const timeoutId = setTimeout(
      () => setLoadedCheckId(checkId),
      MOCK_MUTATION_DELAY_MS,
    );
    return () => clearTimeout(timeoutId);
  }, [checkId]);

  return loadedCheckId !== checkId;
}
