import { useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import {
  useDeleteActionMutation,
  useUpdateHttpActionMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import { List, Stack, Text } from "metabase/ui";
import type { DataApp, HttpAction } from "metabase-types/api";

export type HttpActionArchiveChange = "archive" | "restore" | "delete";

type HttpActionArchiveModalProps = {
  action: HttpAction;
  change: HttpActionArchiveChange;
  /** The data apps that list the action, which the change affects. */
  apps: DataApp[];
  /** Whether the page has changes that the change discards, which the confirmation then says. */
  hasUnsavedChanges?: boolean;
  /** Called after the change is made, before `onClose`. */
  onSuccess?: () => void;
  onClose: () => void;
};

export function HttpActionArchiveModal({
  action,
  change,
  apps,
  hasUnsavedChanges = false,
  onSuccess,
  onClose,
}: HttpActionArchiveModalProps) {
  const [updateHttpAction] = useUpdateHttpActionMutation();
  const [deleteAction] = useDeleteActionMutation();
  const { sendSuccessToast } = useMetadataToasts();
  const [errorMessage, setErrorMessage] = useState<string>();
  const copy = getCopy(change, action.name);

  const applyChange = () =>
    change === "delete"
      ? deleteAction(action.id).unwrap()
      : updateHttpAction({
          id: action.id,
          archived: change === "archive",
        }).unwrap();

  const handleConfirm = async () => {
    try {
      await applyChange();
      sendSuccessToast(copy.success);
      onSuccess?.();
      onClose();
    } catch (error) {
      setErrorMessage(getErrorMessage(error));
    }
  };

  return (
    <ConfirmModal
      opened
      title={copy.title}
      content={
        apps.length > 0 || hasUnsavedChanges ? (
          <Stack gap="sm">
            {apps.length > 0 && (
              <>
                <Text>{copy.appsMessage}</Text>
                <List>
                  {apps.map((app) => (
                    <List.Item key={app.id}>{app.name}</List.Item>
                  ))}
                </List>
              </>
            )}
            {hasUnsavedChanges && (
              <Text>{t`Your unsaved changes will be lost.`}</Text>
            )}
          </Stack>
        ) : undefined
      }
      message={copy.message}
      confirmButtonText={copy.confirm}
      confirmButtonProps={change === "restore" ? { color: "brand" } : undefined}
      errorMessage={errorMessage}
      onConfirm={handleConfirm}
      onClose={onClose}
    />
  );
}

function getCopy(change: HttpActionArchiveChange, name: string) {
  return match(change)
    .with("archive", () => ({
      title: t`Archive ${name}?`,
      message: t`Apps can't run it while it's archived.`,
      appsMessage: t`These apps list it and will stop opening:`,
      confirm: t`Archive`,
      success: t`${name} archived`,
    }))
    .with("restore", () => ({
      title: t`Restore ${name}?`,
      message: t`Apps that list it can run it again.`,
      appsMessage: t`These apps list it and can use it again:`,
      confirm: t`Restore`,
      success: t`${name} restored`,
    }))
    .with("delete", () => ({
      title: t`Delete ${name} permanently?`,
      message: t`This can't be undone.`,
      appsMessage: t`These apps list it and won't open until it's removed from their allowed actions:`,
      confirm: t`Delete permanently`,
      success: t`${name} deleted`,
    }))
    .exhaustive();
}
