import { useCallback, useEffect, useRef, useState } from "react";

import type * as Lib from "metabase-lib";

import {
  type FormulaGenerationResult,
  useFormulaGenerator,
} from "../../FormulaGeneratorProvider";

import {
  getFormulaGenerationRequest,
  truncateErrorMessage,
} from "./formula-generation-request";

type UseFormulaGenerationOptions = {
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
};

/**
 * Asks AI for a custom column formula, one request at a time.
 *
 * `stop`, a newer request, and unmounting cancel the request in flight, so its answer is
 * never returned.
 */
export function useFormulaGeneration({
  query,
  stageIndex,
  availableColumns,
}: UseFormulaGenerationOptions) {
  const generator = useFormulaGenerator();
  const controllerRef = useRef<AbortController | null>(null);
  const [isGenerating, setIsGenerating] = useState(false);

  const stop = useCallback(() => {
    controllerRef.current?.abort();
    controllerRef.current = null;
    setIsGenerating(false);
  }, []);

  useEffect(() => stop, [stop]);

  const generate = useCallback(
    async (
      prompt: string,
      source: string,
    ): Promise<FormulaGenerationResult> => {
      if (generator == null) {
        return { status: "cancelled" };
      }
      const result = getFormulaGenerationRequest({
        query,
        stageIndex,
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
    [generator, query, stageIndex, availableColumns],
  );

  return {
    access: generator?.access ?? "unavailable",
    isGenerating,
    generate,
    stop,
  };
}
