import { t } from "ttag";

import type {
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemStatus,
  RemoteSyncEditor,
} from "metabase-types/api";

export function getDefaultCommitMessage(applicationName: string) {
  return t`Exported from ${applicationName}`;
}

export function getEditorName(editor: RemoteSyncEditor): string {
  const fullName = [editor.first_name, editor.last_name]
    .filter((part) => part != null && part.trim() !== "")
    .join(" ");
  return fullName || editor.email;
}

export function getLatestChangeAt(item: RemoteSyncDirtyItem): string | null {
  return item.changed_by[0]?.last_changed_at ?? null;
}

export function getStatusLabel(status: RemoteSyncDirtyItemStatus): string {
  switch (status) {
    case "create":
      return t`Added`;
    case "update":
      return t`Changed`;
    case "delete":
      return t`Deleted`;
    case "removed":
      return t`No longer synced`;
  }
}
