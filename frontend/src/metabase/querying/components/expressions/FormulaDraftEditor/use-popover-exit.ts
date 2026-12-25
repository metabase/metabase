import {
  type KeyboardEvent,
  type Ref,
  useImperativeHandle,
  useRef,
  useState,
} from "react";

import { useCloseModal } from "../Editor/CloseModal";

/** Runs `exit` now, after the user confirms, or never. Without `ask`, only unchanged text exits. */
export type FormulaExitGuard = (
  exit: () => void,
  options: { ask: boolean },
) => void;

type UsePopoverExitOptions = {
  hasUnappliedText: boolean;
  exitGuard?: Ref<FormulaExitGuard>;
  onBack: () => void;
  onClose: () => void;
};

/**
 * Asks before Back, Escape, an outside click or the host's guarded action loses the
 * unapplied text. The discard dialog then runs the exit that asked, once.
 */
export function usePopoverExit({
  hasUnappliedText,
  exitGuard,
  onBack,
  onClose,
}: UsePopoverExitOptions) {
  const { showModal, openModal, closeModal } = useCloseModal({
    allowPopoverExit: !hasUnappliedText,
  });
  // the exit that the discard dialog runs; none closes the editor
  const [pendingExit, setPendingExit] = useState<(() => void) | null>(null);
  const rootRef = useRef<HTMLDivElement>(null);

  const confirmExit = (exit: () => void) => {
    setPendingExit(() => exit);
    openModal();
  };

  useImperativeHandle(exitGuard, () => (exit, { ask }) => {
    if (!hasUnappliedText) {
      exit();
    } else if (ask && !showModal) {
      confirmExit(exit);
    }
  });

  const handleBack = () => {
    if (hasUnappliedText) {
      confirmExit(onBack);
    } else {
      onBack();
    }
  };

  const handleKeepEditing = () => {
    setPendingExit(null);
    closeModal();
    // the closing dialog leaves the focus on the page, so the formula or prompt takes it back
    requestAnimationFrame(() =>
      rootRef.current
        ?.querySelector<HTMLElement>('textarea, [contenteditable="true"]')
        ?.focus(),
    );
  };

  // Back sits outside the editor, so this handles the Escape that nothing else consumed
  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isUnhandledEscape =
      event.key === "Escape" &&
      !event.defaultPrevented &&
      !event.nativeEvent.isComposing;
    if (isUnhandledEscape && hasUnappliedText) {
      event.preventDefault();
      event.stopPropagation();
      openModal();
    }
  };

  return {
    rootRef,
    showModal,
    handleBack,
    handleKeepEditing,
    handleKeyDown,
    handleDiscard: pendingExit ?? onClose,
  };
}
