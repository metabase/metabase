import { type ComponentProps, type ReactNode, useState } from "react";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import { List, Stack, Text } from "metabase/ui";

type AffectedItem = {
  id: string | number;
  name: string;
};

type AffectedItems = { label: string; items: AffectedItem[] };

/** What a change affects: `label`, then the names of `items`. */
export function AffectedItemList({ label, items }: AffectedItems) {
  return (
    <Stack gap="sm">
      <Text>{label}</Text>
      <List>
        {items.map((item) => (
          <List.Item key={item.id}>{item.name}</List.Item>
        ))}
      </List>
    </Stack>
  );
}

type ChangeConfirmModalProps = {
  title: string;
  /** What the change affects, listed under `label` when there is any. */
  affected?: AffectedItems;
  /** What else the confirmation says, under the affected items. */
  content?: ReactNode;
  message: string;
  confirmButtonText: string;
  confirmButtonProps?: ComponentProps<
    typeof ConfirmModal
  >["confirmButtonProps"];
  successMessage: string;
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
      content={
        hasBody ? (
          <Stack gap="sm">
            {affected !== undefined && affectedItems.length > 0 && (
              <AffectedItemList {...affected} />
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
