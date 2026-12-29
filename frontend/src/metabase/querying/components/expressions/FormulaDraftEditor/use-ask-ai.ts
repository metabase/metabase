import type { Extension } from "@codemirror/state";
import { keymap } from "@codemirror/view";
import { useCallback, useMemo, useState } from "react";

import type {
  AiFormulaGeneratorAccess,
  AiFormulaResult,
} from "../AiFormulaGenerator";

import {
  type AiGenerationResult,
  type CustomExpressionLocation,
  type CustomExpressionMode,
  trackAiGenerationCompleted,
  trackModeSwitched,
} from "./analytics";

/** Generates one formula at a time; `stop` cancels the request in flight. */
export type AskAiGeneration = {
  access: AiFormulaGeneratorAccess;
  isGenerating: boolean;
  generate: (prompt: string, source: string) => Promise<AiFormulaResult>;
  stop: () => void;
};

type UseAskAiOptions = {
  location: CustomExpressionLocation;
  generation: AskAiGeneration | undefined;
  isNewClause: boolean;
  source: string;
  onSourceChange: (source: string) => void;
  /** Returns the message that says why the generated formula didn't run, or null. */
  onGenerated: (expression: string, name?: string) => Promise<string | null>;
  onEnterCode: () => void;
  onClearCode: () => void;
};

/**
 * A new clause starts in Ask AI mode when AI is available. An existing one starts in code
 * mode. A generated formula that is valid goes into the code and runs.
 */
export function useAskAi({
  location,
  generation = NO_GENERATION,
  isNewClause,
  source,
  onSourceChange,
  onGenerated,
  onEnterCode,
  onClearCode,
}: UseAskAiOptions) {
  const [selectedMode, setSelectedMode] = useState<CustomExpressionMode | null>(
    null,
  );
  const [prompt, setPrompt] = useState("");
  // the prompt of the last formula that AI generated, which stays to edit and send again
  const [lastRunPrompt, setLastRunPrompt] = useState<string | null>(null);
  const [isLastRunRemoved, setIsLastRunRemoved] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const isAvailable = generation.access === "available";
  const defaultMode = isNewClause ? "ai" : "code";
  const mode: CustomExpressionMode = isAvailable
    ? (selectedMode ?? defaultMode)
    : "code";
  const attachment = source.trim() !== "" ? source : null;
  const hasUnsentPrompt = prompt.trim() !== "" && prompt !== lastRunPrompt;
  // after its formula is removed, the answered prompt can run again
  const hasPromptToRun =
    mode === "ai" &&
    (hasUnsentPrompt || (isLastRunRemoved && prompt === lastRunPrompt));

  const showCode = useCallback(() => {
    setSelectedMode("code");
    setError(null);
  }, []);

  const enterCode = useCallback(() => {
    showCode();
    onEnterCode();
  }, [showCode, onEnterCode]);

  /** For the user's own choice of a mode, which counts as a switch in analytics. */
  const switchMode = useCallback(
    (mode: CustomExpressionMode) => {
      trackModeSwitched(location, mode);
      if (mode === "ai") {
        setSelectedMode("ai");
        setError(null);
      } else {
        enterCode();
      }
    },
    [location, enterCode],
  );

  const changePrompt = useCallback((prompt: string) => {
    setPrompt(prompt);
    setError(null);
  }, []);

  // code typed before AI access is known stays in code mode
  const changeCode = useCallback(
    (source: string) => {
      if (mode === "code") {
        setSelectedMode("code");
      }
      onSourceChange(source);
    },
    [mode, onSourceChange],
  );

  const removeAttachment = useCallback(() => {
    onClearCode();
    setIsLastRunRemoved(true);
  }, [onClearCode]);

  const submit = async () => {
    const isEmptyPrompt = prompt.trim() === "";
    if (isEmptyPrompt || generation.isGenerating) {
      return;
    }
    setError(null);
    const startTime = Date.now();
    const result = await generation.generate(prompt, attachment ?? "");
    const durationMs = Date.now() - startTime;
    const trackCompleted = (result: AiGenerationResult) =>
      trackAiGenerationCompleted({
        location,
        detail: attachment !== null ? "revise" : "generate",
        result,
        durationMs,
      });
    if (result.status === "cancelled") {
      trackCompleted("cancelled");
      return;
    }
    if (result.status === "error") {
      trackCompleted("failure");
      setError(result.message);
      return;
    }
    const runError = await onGenerated(result.expression, result.name);
    trackCompleted(runError === null ? "success" : "invalid");
    if (runError !== null) {
      setError(runError);
      return;
    }
    setLastRunPrompt(prompt);
    setIsLastRunRemoved(false);
    enterCode();
  };

  const codeExtensions = useMemo(
    () => (isAvailable ? [getExitCodeKeymap(() => switchMode("ai"))] : []),
    [isAvailable, switchMode],
  );

  return {
    isAvailable,
    mode,
    prompt,
    attachment,
    error,
    isGenerating: generation.isGenerating,
    hasPromptToRun,
    hasPendingPrompt: hasUnsentPrompt || generation.isGenerating,
    codeExtensions,
    changeCode,
    changePrompt,
    removeAttachment,
    showCode,
    enterCode,
    switchMode,
    submit,
    stop: generation.stop,
  };
}

const NO_GENERATION: AskAiGeneration = {
  access: "unavailable",
  isGenerating: false,
  generate: async () => ({ status: "cancelled" }),
  stop: () => undefined,
};

/** Backspace in empty code goes back to the prompt, like deleting the `=`. */
function getExitCodeKeymap(onExitCode: () => void): Extension {
  return keymap.of([
    {
      key: "Backspace",
      run: (view) => {
        if (view.state.doc.length > 0) {
          return false;
        }
        onExitCode();
        return true;
      },
    },
  ]);
}
