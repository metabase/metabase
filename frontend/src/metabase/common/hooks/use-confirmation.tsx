import {
  type ReactNode,
  useCallback,
  useEffect,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import type { ButtonProps, MantineSize } from "metabase/ui";

export type ConfirmationState = {
  title: string;
  message?: string | ReactNode;
  onConfirm: () => void;
  onCancel?: () => void;
  confirmButtonText?: string;
  cancelButtonText?: string;
  confirmButtonProps?: Omit<ButtonProps, "onClick" | "children">;
  size?: MantineSize;
};

/**
 * A confirm dialog to show with `show`. `modalContent` is the dialog while it is open, else null. When the dialog
 * closes, focus returns to the element that had it when the dialog opened, if that element is still on the page.
 */
export const useConfirmation = () => {
  const [confirmationState, setConfirmationState] =
    useState<ConfirmationState | null>(null);
  // `Modal` unmounts Mantine's modal while closed, so Mantine never sees it open and can't return focus itself.
  // Not `useFocusReturn`: it reads the active element in an effect after the dialog opens, when the dialog may already
  // hold focus. `show` captures the opener before that, and keeps the first one when `show` runs again while open.
  const openerRef = useRef<HTMLElement | null>(null);

  useEffect(() => {
    if (confirmationState == null) {
      openerRef.current?.focus({ preventScroll: true });
      openerRef.current = null;
    }
  }, [confirmationState]);

  const handleClose = () => {
    setConfirmationState(null);
  };

  const modalContent = confirmationState ? (
    <ConfirmModal
      opened
      onConfirm={() => {
        confirmationState.onConfirm();
        handleClose();
      }}
      onClose={() => {
        confirmationState.onCancel?.();
        handleClose();
      }}
      data-testid="confirm-modal"
      title={confirmationState.title}
      message={confirmationState?.message}
      confirmButtonText={confirmationState.confirmButtonText}
      confirmButtonProps={confirmationState.confirmButtonProps}
      size={confirmationState.size}
    />
  ) : null;

  const show = useCallback(
    ({
      title,
      message,
      onConfirm,
      onCancel,
      confirmButtonText = t`Confirm`,
      cancelButtonText = t`Cancel`,
      confirmButtonProps,
      size,
    }: ConfirmationState) => {
      if (
        openerRef.current == null &&
        document.activeElement instanceof HTMLElement
      ) {
        openerRef.current = document.activeElement;
      }
      setConfirmationState({
        title,
        message,
        onConfirm,
        onCancel,
        confirmButtonText,
        cancelButtonText,
        confirmButtonProps,
        size,
      });
    },
    [],
  );

  return { modalContent, show };
};
