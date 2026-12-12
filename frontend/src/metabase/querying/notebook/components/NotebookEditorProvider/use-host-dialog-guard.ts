import { type RefObject, useEffect } from "react";

const CONTROL_SELECTOR = "button, a[href], [role=button]";

/**
 * When the notebook is in a dialog, a click on a dialog control outside the notebook,
 * such as the close button or the footer Cancel, waits for the user to discard the
 * changed draft. The click then happens again.
 */
export function useHostDialogGuard({
  rootRef,
  isEnabled,
  isDirtyRef,
  runAfterDiscard,
}: {
  rootRef: RefObject<HTMLElement | null> | undefined;
  isEnabled: boolean;
  /** Read on each click, so the click that runs after a discard goes through. */
  isDirtyRef: RefObject<boolean>;
  runAfterDiscard: (action: () => void) => void;
}) {
  useEffect(() => {
    const root = rootRef?.current;
    const dialog = root?.closest("[role=dialog]");
    if (!isEnabled || root == null || dialog == null) {
      return;
    }

    const handleClick = (event: MouseEvent) => {
      const target = event.target;
      if (!isDirtyRef.current || !(target instanceof Element)) {
        return;
      }
      const control = target.closest(CONTROL_SELECTOR);
      const isHostControl =
        control instanceof HTMLElement &&
        dialog.contains(control) &&
        !root.contains(control);
      if (!isHostControl) {
        return;
      }
      event.preventDefault();
      event.stopPropagation();
      runAfterDiscard(() => control.click());
    };

    window.addEventListener("click", handleClick, { capture: true });
    return () => {
      window.removeEventListener("click", handleClick, { capture: true });
    };
  }, [rootRef, isEnabled, isDirtyRef, runAfterDiscard]);
}
