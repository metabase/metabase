import { t } from "ttag";

import { List, Stack, Text } from "metabase/ui";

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
      content={
        stored.actions.length > 0 ? (
          <Stack gap="sm">
            <Text>{t`These actions use it and will see it as not set:`}</Text>
            <List>
              {stored.actions.map((action) => (
                <List.Item key={action.id}>{action.name}</List.Item>
              ))}
            </List>
          </Stack>
        ) : undefined
      }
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
