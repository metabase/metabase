import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { isAbortError } from "metabase/api/client";
import { getErrorMessage } from "metabase/api/utils";
import { useGenerateCustomExpressionMutation } from "metabase/metabot/api";
import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { getMetabotEntityId } from "metabase/metabot/state";
import type {
  FormulaGenerationRequest,
  FormulaGenerationResult,
  FormulaGenerator,
  FormulaGeneratorAccess,
} from "metabase/querying/notebook/components/FormulaGeneratorProvider";
import { useSetting } from "metabase/settings";

/** Generates the notebook's formulas with Metabot, for users who may ask it questions. */
export function useNotebookFormulaGenerator(): FormulaGenerator {
  const [generateCustomExpression] = useGenerateCustomExpressionMutation();
  const { hasNlqAccess, isLoading } = useUserMetabotPermissions();
  // the endpoint runs on the mini model, whose connection can differ from Metabot's
  const isMiniModelConfigured = !!useSetting("llm-mini-model-configured?");

  const generate = useCallback(
    async (
      request: FormulaGenerationRequest,
      signal: AbortSignal,
    ): Promise<FormulaGenerationResult> => {
      const mutation = generateCustomExpression({
        ...request,
        metabot_id: getMetabotEntityId(),
      });
      if (signal.aborted) {
        mutation.abort();
      }
      signal.addEventListener("abort", () => mutation.abort(), { once: true });
      const { data, error } = await mutation;
      if (signal.aborted || isAbortError(error)) {
        return { status: "cancelled" };
      }
      if (data == null) {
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

  const access = getAccess(isLoading, hasNlqAccess && isMiniModelConfigured);
  return useMemo(() => ({ access, generate }), [access, generate]);
}

function getAccess(
  isLoading: boolean,
  isAvailable: boolean,
): FormulaGeneratorAccess {
  if (isLoading) {
    return "loading";
  }
  return isAvailable ? "available" : "unavailable";
}
