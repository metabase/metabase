import { match } from "ts-pattern";
import { t } from "ttag";

import { Text } from "metabase/ui";
import {
  useDeleteHttpActionMutation,
  useUpdateHttpActionMutation,
} from "metabase-enterprise/api";
import type { DataApp, HttpAction } from "metabase-types/api";

import { ChangeConfirmModal } from "../ChangeConfirmModal";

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
  const [deleteHttpAction] = useDeleteHttpActionMutation();
  const copy = getCopy(change, action.name);

  const applyChange = () =>
    change === "delete"
      ? deleteHttpAction(action.id).unwrap()
      : updateHttpAction({
          id: action.id,
          archived: change === "archive",
        }).unwrap();

  return (
    <ChangeConfirmModal
      title={copy.title}
      affected={{ label: copy.appsMessage, items: apps }}
      content={
        hasUnsavedChanges ? (
          <Text>{t`Your unsaved changes will be lost.`}</Text>
        ) : undefined
      }
      message={copy.message}
      confirmButtonText={copy.confirm}
      confirmButtonProps={change === "restore" ? { color: "brand" } : undefined}
      successMessage={copy.success}
      onConfirm={applyChange}
      onSuccess={onSuccess}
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
