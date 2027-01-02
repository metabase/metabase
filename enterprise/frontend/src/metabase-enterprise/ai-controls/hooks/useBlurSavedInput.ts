import { useCallback, useEffect, useRef } from "react";

import { useBeforeUnload } from "metabase/common/hooks/use-before-unload";

import { useHydratedInput } from "./useHydratedInput";

type UseBlurSavedInputOpts = {
  value: string | null | undefined;
  isLoading: boolean;
  /** Called with the trimmed text, only when it differs from the text that was last loaded or saved. */
  onSave: (value: string) => void;
};

/**
 * Holds the text of an input and saves it on blur and on unmount. While there
 * is unsaved text, the browser warns before it closes the page.
 */
export function useBlurSavedInput({
  value,
  isLoading,
  onSave,
}: UseBlurSavedInputOpts) {
  const lastSavedRef = useRef(value);

  const { inputValue, setInputValueFromUser: handleInputChange } =
    useHydratedInput({
      value,
      isLoading,
      onHydrate: useCallback((hydratedValue: string | null | undefined) => {
        lastSavedRef.current = hydratedValue;
      }, []),
    });

  const trimmedInput = (inputValue ?? "").trim();
  const trimmedSaved = (lastSavedRef.current ?? "").trim();
  const isDirty = trimmedInput !== trimmedSaved;

  useBeforeUnload(isDirty);

  const save = useCallback(() => {
    if (!isDirty) {
      return;
    }
    lastSavedRef.current = trimmedInput;
    onSave(trimmedInput);
  }, [isDirty, trimmedInput, onSave]);

  // Track the latest `save` so the unmount cleanup can fire it. Browser back
  // doesn't fire blur on the focused textarea, so the cleanup is what saves.
  const saveRef = useRef(save);
  saveRef.current = save;

  // Persist a pending edit on SPA navigation away.
  useEffect(() => () => saveRef.current(), []);

  return {
    inputValue,
    handleInputChange,
    handleBlur: save,
  };
}
