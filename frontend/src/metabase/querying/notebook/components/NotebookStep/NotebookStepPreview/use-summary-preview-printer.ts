import { useAsync } from "react-use";

import {
  type ExpressionPartsPrinter,
  loadExpressionPartsPrinter,
} from "metabase/querying/expressions";

type SummaryPreviewPrinter =
  | { isLoading: true }
  | { isLoading: false; printer: ExpressionPartsPrinter | null };

/**
 * Loads the expression printer for a summarize step only. The printer is null for other
 * steps, and when it fails to load, so that the step shows its standard preview.
 */
export function useSummaryPreviewPrinter(
  isSummarizeStep: boolean,
): SummaryPreviewPrinter {
  const { loading, value } = useAsync(
    async () => (isSummarizeStep ? loadExpressionPartsPrinter() : null),
    [isSummarizeStep],
  );
  if (!isSummarizeStep) {
    return { isLoading: false, printer: null };
  }
  if (loading) {
    return { isLoading: true };
  }
  return { isLoading: false, printer: value ?? null };
}
