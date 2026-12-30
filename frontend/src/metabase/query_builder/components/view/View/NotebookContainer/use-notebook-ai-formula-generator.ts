import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { useGenerateCustomExpressionMutation } from "metabase/api";
import { isAbortError } from "metabase/api/client";
import { getErrorMessage } from "metabase/api/utils";
import type {
  AiFormulaGenerator,
  AiFormulaRequest,
  AiFormulaResult,
} from "metabase/querying/components/expressions/AiFormulaGenerator";

import { useAiFormulaAccess } from "../../use-ai-formula-access";

export function useNotebookAiFormulaGenerator(): AiFormulaGenerator {
  const [generateCustomExpression] = useGenerateCustomExpressionMutation();
  const access = useAiFormulaAccess();
  const generate = useCallback(
    async (
      request: AiFormulaRequest,
      signal: AbortSignal,
    ): Promise<AiFormulaResult> => {
      const mutation = generateCustomExpression(request);
      if (signal.aborted) {
        mutation.abort();
      }
      signal.addEventListener("abort", () => mutation.abort(), { once: true });
      const { data, error } = await mutation;
      if (signal.aborted || isAbortError(error)) {
        return { status: "cancelled" };
      }
      if (data === undefined) {
        return {
          status: "error",
          message: getErrorMessage(
            error,
            t`Couldn't generate a formula. Try again.`,
          ),
        };
      }
      return {
        status: "generated",
        expression: data.expression,
        name: data.name,
      };
    },
    [generateCustomExpression],
  );

  return useMemo(() => ({ access, generate }), [access, generate]);
}
