import { type ComponentProps, type ReactNode, useState } from "react";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import { List, Stack, Text } from "metabase/ui";

type AffectedItem = {
  id: string | number;
  name: string;
};

type ChangeConfirmModalProps = {
  title: string;
  /** What the change affects, listed under `label` when there is any. */
  affected?: { label: string; items: AffectedItem[] };
  /** What else the confirmation says, under the affected items. */
  content?: ReactNode;
  message: string;
  confirmButtonText: string;
  confirmButtonProps?: ComponentProps<
    typeof ConfirmModal
  >["confirmButtonProps"];
  /** Toasted once the change is made; none when `onConfirm` says it itself. */
  successMessage?: string;
  /** Makes the change. A rejection keeps the confirmation open with its error. */
  onConfirm: () => Promise<unknown>;
  /** Called after the change is made, before `onClose`. */
  onSuccess?: () => void;
  onClose: () => void;
};

/** Confirms a change, lists what it affects, and makes it: a success toasts and closes, an error shows in the footer. */
export function ChangeConfirmModal({
  title,
  affected,
  content,
  message,
  confirmButtonText,
  confirmButtonProps,
  successMessage,
  onConfirm,
  onSuccess,
  onClose,
}: ChangeConfirmModalProps) {
  const { sendSuccessToast } = useMetadataToasts();
  const [errorMessage, setErrorMessage] = useState<string>();
  const affectedItems = affected?.items ?? [];
  const hasBody = affectedItems.length > 0 || content !== undefined;

  const handleConfirm = async () => {
    try {
      await onConfirm();
      if (successMessage !== undefined) {
        sendSuccessToast(successMessage);
      }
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
      content={
        hasBody ? (
          <Stack gap="sm">
            {affectedItems.length > 0 && (
              <>
                <Text>{affected?.label}</Text>
                <List>
                  {affectedItems.map((item) => (
                    <List.Item key={item.id}>{item.name}</List.Item>
                  ))}
                </List>
              </>
            )}
            {content}
          </Stack>
        ) : undefined
      }
      message={message}
      confirmButtonText={confirmButtonText}
      confirmButtonProps={confirmButtonProps}
      errorMessage={errorMessage}
      onConfirm={handleConfirm}
      onClose={onClose}
    />
  );
}
