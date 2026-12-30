import { type RefObject, useEffect, useRef } from "react";

type UseGenerationFocusOptions = {
  isGenerating: boolean;
  isAiMode: boolean;
  stopButtonRef: RefObject<HTMLButtonElement | null>;
  promptRef: RefObject<HTMLTextAreaElement | null>;
};

/**
 * Run and Stop replace each other, which leaves the keyboard focus on the page body. Then
 * the focus goes to Stop when a request starts, and back to the prompt when it ends.
 * Focus that is anywhere else stays where it is.
 */
export function useGenerationFocus({
  isGenerating,
  isAiMode,
  stopButtonRef,
  promptRef,
}: UseGenerationFocusOptions) {
  const wasGeneratingRef = useRef(isGenerating);

  useEffect(() => {
    const wasGenerating = wasGeneratingRef.current;
    wasGeneratingRef.current = isGenerating;
    const isFocusLost = document.activeElement === document.body;
    if (wasGenerating === isGenerating || !isFocusLost) {
      return;
    }
    if (isGenerating) {
      stopButtonRef.current?.focus();
    } else if (isAiMode) {
      promptRef.current?.focus();
    }
  }, [isGenerating, isAiMode, stopButtonRef, promptRef]);
}
