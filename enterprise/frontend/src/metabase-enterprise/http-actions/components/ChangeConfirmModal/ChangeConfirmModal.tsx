import { type ReactNode, useState } from "react";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";

type ChangeConfirmModalProps = {
  title: string;
  /** Shown above `message`, such as what the change affects. */
  content?: ReactNode;
  message: string;
  confirmButtonText: string;
  successMessage: string;
  /** Makes the change. A rejection keeps the confirmation open with its error. */
  onConfirm: () => Promise<unknown>;
  /** Called after the change is made, before `onClose`. */
  onSuccess?: () => void;
  onClose: () => void;
};

/** Confirms a change and makes it: a success toasts and closes, an error shows in the footer. */
export function ChangeConfirmModal({
  title,
  content,
  message,
  confirmButtonText,
  successMessage,
  onConfirm,
  onSuccess,
  onClose,
}: ChangeConfirmModalProps) {
  const { sendSuccessToast } = useMetadataToasts();
  const [errorMessage, setErrorMessage] = useState<string>();

  const handleConfirm = async () => {
    try {
      await onConfirm();
      sendSuccessToast(successMessage);
      onSuccess?.();
      onClose();
    } catch (error) {
      setErrorMessage(getErrorMessage(error));
    }
  };

  return (
    <ConfirmModal
      opened
      title={title}
      content={content}
      message={message}
      confirmButtonText={confirmButtonText}
      errorMessage={errorMessage}
      onConfirm={handleConfirm}
      onClose={onClose}
    />
  );
}
