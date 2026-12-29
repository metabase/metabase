import { useMemo, useRef } from "react";

import type { CustomExpressionOrigin } from "./analytics";

type AiExpression = {
  source: string;
  formula: string | null;
  isErased: boolean;
};

/**
 * Tells how the user wrote the formula. An AI formula that Run only formats stays
 * `ai_generated`, and a formula written after the AI formula is erased is `manual`.
 */
export function useExpressionOrigin() {
  const aiExpressionRef = useRef<AiExpression | null>(null);

  return useMemo(
    () => ({
      startFromAi: (source: string) => {
        aiExpressionRef.current = { source, formula: null, isErased: false };
      },
      setFormatted: (source: string, formula: string) => {
        if (aiExpressionRef.current?.source === source) {
          aiExpressionRef.current.formula = formula;
        }
      },
      erase: () => {
        if (aiExpressionRef.current !== null) {
          aiExpressionRef.current.isErased = true;
        }
      },
      getOrigin: (formula: string): CustomExpressionOrigin => {
        const aiExpression = aiExpressionRef.current;
        if (aiExpression === null) {
          return "manual";
        }
        if (aiExpression.formula === formula) {
          return "ai_generated";
        }
        return aiExpression.isErased ? "manual" : "ai_edited";
      },
    }),
    [],
  );
}
