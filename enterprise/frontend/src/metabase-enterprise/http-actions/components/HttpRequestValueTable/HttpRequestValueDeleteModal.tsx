import { t } from "ttag";

import { ChangeConfirmModal } from "../ChangeConfirmModal";

import type { StoredHttpRequestValue } from "./utils";

type HttpRequestValueDeleteModalProps<Stored extends StoredHttpRequestValue> = {
  stored: Stored;
  onDelete: (stored: Stored) => Promise<unknown>;
  /** Called once it's deleted, before `onClose`. */
  onDeleted?: () => void;
  onClose: () => void;
};

/** Confirms deleting a stored secret or variable, listing the actions that use it. */
export function HttpRequestValueDeleteModal<
  Stored extends StoredHttpRequestValue,
>({
  stored,
  onDelete,
  onDeleted,
  onClose,
}: HttpRequestValueDeleteModalProps<Stored>) {
  return (
    <ChangeConfirmModal
      title={t`Delete ${stored.name}?`}
      affected={{
        label: t`These actions use it and will see it as not set:`,
        items: stored.actions,
      }}
      message={
        stored.actions.length > 0
          ? t`This can't be undone.`
          : t`No action uses it. This can't be undone.`
      }
      confirmButtonText={t`Delete`}
      successMessage={t`${stored.name} deleted`}
      onConfirm={() => onDelete(stored)}
      onSuccess={onDeleted}
      onClose={onClose}
    />
  );
}
