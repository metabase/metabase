import { useEffect, useRef } from "react";

/**
 * The ref's element takes the focus when `isOpen` turns false while no element has the
 * focus, for example when the focused control was removed together with the editor
 * that closed.
 */
export function useFocusAfterClose<T extends HTMLElement>(isOpen: boolean) {
  const ref = useRef<T>(null);
  const wasOpenRef = useRef(isOpen);

  useEffect(() => {
    const isClosed = wasOpenRef.current && !isOpen;
    wasOpenRef.current = isOpen;
    const isFocusLost = document.activeElement === document.body;
    if (isClosed && isFocusLost) {
      ref.current?.focus();
    }
  }, [isOpen]);

  return ref;
}
