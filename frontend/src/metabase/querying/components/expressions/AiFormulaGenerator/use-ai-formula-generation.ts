import { useCallback, useEffect, useRef, useState } from "react";

import type * as Lib from "metabase-lib";

import { useAiFormulaGenerator } from "./AiFormulaGeneratorProvider";
import {
  getAiFormulaRequest,
  truncateErrorMessage,
} from "./ai-formula-request";
import type { AiFormulaResult } from "./types";

type UseAiFormulaGenerationOptions = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
};

/**
 * Runs one request at a time. `stop`, a newer request, and unmounting cancel the request
 * in flight, so its answer is never returned.
 */
export function useAiFormulaGeneration({
  query,
  stageIndex,
  expressionMode,
  availableColumns,
}: UseAiFormulaGenerationOptions) {
  const generator = useAiFormulaGenerator();
  const controllerRef = useRef<AbortController | null>(null);
  const [isGenerating, setIsGenerating] = useState(false);

  const stop = useCallback(() => {
    controllerRef.current?.abort();
    controllerRef.current = null;
    setIsGenerating(false);
  }, []);

  useEffect(() => stop, [stop]);

  const generate = useCallback(
    async (prompt: string, source: string): Promise<AiFormulaResult> => {
      if (generator === null) {
        return { status: "cancelled" };
      }
      const result = getAiFormulaRequest({
        query,
        stageIndex,
        expressionMode,
        columns: availableColumns,
        prompt,
        source,
      });
      if (result.status === "error") {
        return result;
      }

      controllerRef.current?.abort();
      const controller = new AbortController();
      controllerRef.current = controller;
      setIsGenerating(true);
      const response = await generator.generate(
        result.request,
        controller.signal,
      );
      if (controller.signal.aborted) {
        return { status: "cancelled" };
      }
      controllerRef.current = null;
      setIsGenerating(false);
      return response.status === "error"
        ? { status: "error", message: truncateErrorMessage(response.message) }
        : response;
    },
    [generator, query, stageIndex, expressionMode, availableColumns],
  );

  return {
    access: generator?.access ?? "unavailable",
    isGenerating,
    generate,
    stop,
  };
}
