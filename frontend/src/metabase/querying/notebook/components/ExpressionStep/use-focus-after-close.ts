import { useEffect, useRef } from "react";

/**
 * Returns a ref for an element that takes the focus when `isOpen` turns false and the
 * focus was lost. The focus is lost when the focused control goes away with what closed.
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
