import type { Extension } from "@codemirror/state";
import { keymap } from "@codemirror/view";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import type * as Lib from "metabase-lib";

import type { NotebookEditorTarget } from "../../NotebookEditorProvider";

import { useFormulaGeneration } from "./use-formula-generation";

export type EditorMode = "ai" | "code";

type UseAskAiOptions = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  availableColumns: Lib.ColumnMetadata[];
  /** The formula in the code editor. */
  source: string;
  onSourceChange: (source: string) => void;
  /**
   * Puts a generated formula in the code and runs it, with the name that AI gave it.
   * Returns why it can't, or null.
   */
  onGenerated: (expression: string, name?: string) => Promise<string | null>;
  /** Called after the editor switches to code mode, to focus the code. */
  onEnterCode: () => void;
};

/**
 * The Ask AI mode of the editor: the prompt, the formula attached to it, and the request.
 *
 * A new column starts in Ask AI mode when AI is available. An existing one starts in code
 * mode. A generated formula that is valid goes into the code and runs.
 */
export function useAskAi({
  query,
  stageIndex,
  target,
  availableColumns,
  source,
  onSourceChange,
  onGenerated,
  onEnterCode,
}: UseAskAiOptions) {
  const generation = useFormulaGeneration({
    query,
    stageIndex,
    availableColumns,
  });
  const [selectedMode, setSelectedMode] = useState<EditorMode | null>(null);
  const [prompt, setPrompt] = useState("");
  // the prompt of the last formula that AI generated, which stays to edit and send again
  const [lastRunPrompt, setLastRunPrompt] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  const isAvailable = generation.access === "available";
  const defaultMode = target.type === "new" ? "ai" : "code";
  const mode: EditorMode = isAvailable ? (selectedMode ?? defaultMode) : "code";
  const attachment = source.trim() !== "" ? source : null;
  const hasPromptToRun =
    mode === "ai" && prompt.trim() !== "" && prompt !== lastRunPrompt;

  const enterCode = useCallback(() => {
    setSelectedMode("code");
    setError(null);
    onEnterCode();
  }, [onEnterCode]);

  const enterAi = useCallback(() => {
    setSelectedMode("ai");
    setError(null);
  }, []);

  const changePrompt = useCallback((prompt: string) => {
    setPrompt(prompt);
    setError(null);
  }, []);

  // code typed before AI access is known stays in code mode, and a snippet
  // inserted from the list of expressions in Ask AI mode keeps that mode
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
    onSourceChange("");
    setLastRunPrompt(null);
  }, [onSourceChange]);

  const submit = async () => {
    const isEmptyPrompt = prompt.trim() === "";
    if (isEmptyPrompt || generation.isGenerating) {
      return;
    }
    setError(null);
    const result = await generation.generate(prompt, attachment ?? "");
    if (result.status === "cancelled") {
      return;
    }
    if (result.status === "error") {
      setError(result.message);
      return;
    }
    const compileError = await onGenerated(result.expression, result.name);
    if (compileError != null) {
      setError(t`The generated formula doesn't work here: ${compileError}`);
      return;
    }
    setLastRunPrompt(prompt);
    enterCode();
  };

  const codeExtensions = useMemo(
    () => (isAvailable ? [getExitCodeKeymap(enterAi)] : []),
    [isAvailable, enterAi],
  );

  return {
    isAvailable,
    mode,
    prompt,
    attachment,
    error,
    isGenerating: generation.isGenerating,
    hasPromptToRun,
    codeExtensions,
    changeCode,
    changePrompt,
    removeAttachment,
    enterCode,
    enterAi,
    submit,
    stop: generation.stop,
  };
}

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
