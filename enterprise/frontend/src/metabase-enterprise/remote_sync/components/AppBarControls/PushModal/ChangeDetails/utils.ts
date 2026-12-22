import { diffLines } from "diff";
import { t } from "ttag";

import type { RemoteSyncDirtyItem, RemoteSyncEditor } from "metabase-types/api";

import { getEditorName } from "../utils";

export type LineCounts = {
  added: number;
  removed: number;
};

export function getEditorNames(editors: RemoteSyncEditor[]): string {
  return editors.map(getEditorName).join(", ");
}

export function getRevertMessage(item: RemoteSyncDirtyItem): string {
  switch (item.sync_status) {
    case "create":
      return t`It was added after the last push, so reverting deletes it. You can't undo this.`;
    case "update":
      return t`It goes back to how it was at the last push.`;
    case "delete":
    case "removed":
      return t`It comes back as it was at the last push.`;
  }
}

export function getLineCounts(
  before: string | null,
  after: string | null,
): LineCounts {
  return diffLines(before ?? "", after ?? "").reduce(
    (counts, part) => ({
      added: counts.added + (part.added ? (part.count ?? 0) : 0),
      removed: counts.removed + (part.removed ? (part.count ?? 0) : 0),
    }),
    { added: 0, removed: 0 },
  );
}
